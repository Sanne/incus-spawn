package dev.incusspawn.config;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

import dev.incusspawn.incus.GuestExec;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqValues;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceUpdate;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.Platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class HostResourceSetup {
    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^a-zA-Z0-9]");

    private static final String OVERLAY_BASE = "/var/lib/incus-spawn/overlays";
    private static final String OVERLAY_CONF = "/etc/incus-spawn/overlay-mounts.conf";
    private static final String OVERLAY_SCRIPT = "/usr/local/sbin/incus-spawn-apply-overlays";
    private static final String OVERLAY_SERVICE = "/etc/systemd/system/incus-spawn-overlays.service";

    private HostResourceSetup() {}

    public static String resolveContainerPath(String source, String path) {
        var resolved = (path != null && !path.isBlank()) ? path : source;
        if (resolved.startsWith("~/")) return "/home/agentuser/" + resolved.substring(2);
        if (resolved.equals("~")) return "/home/agentuser";
        if (resolved.startsWith("http://") || resolved.startsWith("https://")) {
            throw new IllegalArgumentException("'path' is required for URL sources: " + shown(source));
        }
        if (!resolved.startsWith("/")) return "/home/agentuser/" + resolved;
        return resolved;
    }

    public static String expandHostTilde(String source) {
        if (source.startsWith("~/")) return System.getProperty("user.home") + source.substring(1);
        if (source.equals("~")) return System.getProperty("user.home");
        return source;
    }

    public static void addShiftIfSupported(java.util.List<String> args, MachineType machineType) {
        if (machineType == MachineType.CONTAINER && !Platform.isMacOS()) args.add("shift=true");
    }

    /**
     * {@link #addShiftIfSupported}, except for a source on overlayfs owned by uid 1000, which some
     * kernels cannot idmap: Incus then refuses the device with "Required idmapping abilities not
     * available" (#595). That source is what a host resource shows inside an isx instance whose own
     * template mounted it as an overlay, so building there failed. Unshifted, the build's
     * {@link #RAW_IDMAP} shows the owner's files as {@code agentuser}'s, as the shift
     * would. Newer kernels can idmap overlayfs, and isx cannot ask without making the mount, so a
     * source owned by anyone else keeps its shift, which there is what makes it readable.
     */
    static void addShiftIfSupported(java.util.List<String> args, MachineType machineType, String source) {
        if (machineType != MachineType.CONTAINER || Platform.isMacOS()) return;
        var path = Path.of(source);
        if (!"overlay".equals(filesystemType(path)) || ownerUid(path) != IDMAPPED_UID) args.add("shift=true");
    }

    /** The uid a container build's {@link #RAW_IDMAP} maps to itself: {@code agentuser}'s. */
    public static final int IDMAPPED_UID = 1000;

    /**
     * The {@code raw.idmap} a container build sets, which maps {@link #IDMAPPED_UID} and its group
     * to themselves, so a source that uid owns reads as {@code agentuser}'s without a shift.
     */
    public static final String RAW_IDMAP = "both " + IDMAPPED_UID + " " + IDMAPPED_UID;

    /** The filesystem type holding {@code path} ("overlay", "ext4", ...), or null when it cannot be read. */
    static String filesystemType(Path path) {
        try {
            return Files.getFileStore(path).type();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The uid owning {@code path}, or -1 when it cannot be read. */
    static int ownerUid(Path path) {
        try {
            return (Integer) Files.getAttribute(path, "unix:uid");
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    public static String translateForVm(String hostPath) {
        if (!Platform.isMacOS()) return hostPath;
        var home = System.getProperty("user.home");
        if (hostPath.startsWith(home + "/")) {
            return "/host" + hostPath.substring(home.length());
        }
        if (hostPath.equals(home)) {
            return "/host";
        }
        return hostPath;
    }

    /**
     * The host path a disk device's {@code source} refers to: the inverse of
     * {@link #translateForVm}. Null for a macOS source outside the shared home, which names a
     * path inside the appliance VM that the host cannot check.
     */
    public static Path hostPathOfDeviceSource(String source) {
        return hostPathOfDeviceSource(source, Platform.isMacOS(), System.getProperty("user.home"));
    }

    static Path hostPathOfDeviceSource(String source, boolean macOs, String home) {
        if (!macOs) return Path.of(source);
        if (source.equals("/host")) return Path.of(home);
        if (source.startsWith("/host/")) return Path.of(home + source.substring("/host".length()));
        return null;
    }

    static String deviceName(String containerPath) {
        var stripped = containerPath.startsWith("/") ? containerPath.substring(1) : containerPath;
        var name = "hr-" + NOT_ALPHANUMERIC.matcher(stripped).replaceAll("-");
        if (name.length() > 64) {
            var hash = Integer.toHexString(containerPath.hashCode() & 0x7fffffff);
            name = name.substring(0, 55) + "-" + hash;
        }
        return name;
    }

    static String overlayDeviceName(String containerPath) {
        var base = deviceName(containerPath);
        var name = base + "-lo";
        if (name.length() > 64) {
            var hash = Integer.toHexString(containerPath.hashCode() & 0x7fffffff);
            name = base.substring(0, 55) + "-" + hash + "-lo";
        }
        return name;
    }

    /**
     * The guest directory of an overlay's layers. Its path goes into the mount options and into
     * {@link #OVERLAY_CONF}, which a root boot service reads, so a path that would end a field or a
     * line there is refused here too, whatever list the caller holds.
     */
    private static String overlayDir(String containerPath) {
        if (hasLineBreakOrNul(containerPath) || hasOverlayDelimiter(containerPath)) {
            throw new IllegalArgumentException("An overlay host-resource path cannot contain a line break, "
                    + "a NUL character, '|', ',', ':' or '\\': " + shown(containerPath));
        }
        if (endsInWhitespace(containerPath)) {
            throw new IllegalArgumentException("An overlay host-resource path cannot end in whitespace: '"
                    + shown(containerPath) + "'");
        }
        if (climbsAboveRoot(containerPath)) {
            throw new IllegalArgumentException("An overlay host-resource path cannot climb above '/' with '..': "
                    + shown(containerPath));
        }
        return OVERLAY_BASE + containerPath;
    }

    /**
     * Whether a {@code ..} of the path goes above {@code /}. The instance reads such a path as if it
     * stopped at {@code /}, but appended to {@link #OVERLAY_BASE} it leaves the target's own directory there.
     */
    private static boolean climbsAboveRoot(String path) {
        var layers = Path.of(OVERLAY_BASE + path).normalize();
        return !layers.equals(Path.of(OVERLAY_BASE + Path.of(path).normalize()));
    }

    private static boolean hasLineBreakOrNul(String path) {
        return path.chars().anyMatch(c -> c == '\n' || c == '\r' || c == 0);
    }

    /**
     * What separates the fields of {@link #OVERLAY_CONF}, the mount options, and overlayfs's lower layers,
     * and the backslash: overlayfs drops it from a layer's path, so {@code /\.\./x} would be read as
     * {@code /../x}, which {@link #climbsAboveRoot} cannot see.
     */
    private static boolean hasOverlayDelimiter(String path) {
        return path.chars().anyMatch(c -> c == '|' || c == ',' || c == ':' || c == '\\');
    }

    /**
     * Whether the path ends in whitespace, which {@link Container#writeFileScript} strips from the end of
     * {@link #OVERLAY_CONF}: {@code "/etc "} is no system directory, but the boot service would mount at {@code /etc}.
     */
    private static boolean endsInWhitespace(String path) {
        return !path.equals(path.stripTrailing());
    }

    /** The readable device name of a {@code readonly} or {@code overlay} resource, which may be shared. */
    private static String readableName(ImageDef.HostResource hr) {
        var containerPath = resolveContainerPath(hr.getSource(), hr.getPath());
        return "overlay".equals(hr.getMode())
                ? overlayDeviceName(containerPath)
                : deviceName(containerPath);
    }

    /**
     * The disk device name of each {@code readonly} and {@code overlay} resource of one list
     * (#3100). The readable name turns every character but a letter or digit into {@code -}, so
     * {@code a.b} and {@code a-b}, or an overlay's {@code x} and a mount at {@code x/lo}, share one.
     * Those resources each take the readable name shortened and ended with a hash of their
     * container path; every other one keeps its readable name, which existing instances hold.
     * Names are given from the whole list, so attaching and removing a device must read the same list.
     */
    static final class HostDeviceNames {
        private final Map<ImageDef.HostResource, String> names = new java.util.IdentityHashMap<>();
        private final Map<ImageDef.HostResource, String> shared = new java.util.IdentityHashMap<>();

        static HostDeviceNames of(List<ImageDef.HostResource> resources) {
            var byReadable = new LinkedHashMap<String, List<ImageDef.HostResource>>();
            for (var hr : resources) {
                if ("copy".equals(hr.getMode())) continue;
                byReadable.computeIfAbsent(readableName(hr), k -> new ArrayList<>()).add(hr);
            }
            var result = new HostDeviceNames();
            var owner = new java.util.HashMap<String, String>();
            byReadable.forEach((readable, group) -> {
                var clash = group.stream().map(HostDeviceNames::containerPath).distinct().count() > 1;
                for (var hr : group) {
                    var path = containerPath(hr);
                    var name = clash ? hashedName(hr) : readable;
                    if (clash) result.shared.put(hr, readable);
                    var other = owner.putIfAbsent(name, path);
                    if (other != null && !other.equals(path)) {
                        throw new IllegalStateException("The host resources mounted at " + shown(other) + " and "
                                + shown(path) + " would share the device name " + name + ".\n"
                                + "  Change the path of one of them in the template's definition.");
                    }
                    result.names.put(hr, name);
                }
            });
            return result;
        }

        /** The device name of {@code hr}, which must be one of the list's {@code readonly} or {@code overlay} resources. */
        String of(ImageDef.HostResource hr) {
            return names.get(hr);
        }

        /**
         * The names to remove before {@code hr} is attached again: its own, and the readable name it
         * shares with another resource, which an instance made before #3100 holds for one of them.
         */
        List<String> held(ImageDef.HostResource hr) {
            var readable = shared.get(hr);
            return readable == null ? List.of(of(hr)) : List.of(of(hr), readable);
        }

        /**
         * The names to remove from {@code instance} when {@code hr} is no longer mounted at start: its
         * own, and the readable name it shares only when the device under it holds {@code hr}'s source,
         * since an instance made before #3100 holds one device there for whichever clashing resource
         * was attached last, and another resource's mount stays.
         */
        List<String> stale(ImageDef.HostResource hr, JqValue instance) {
            var readable = shared.get(hr);
            if (readable == null) return List.of(of(hr));
            var source = translateForVm(expandHostTilde(hr.getSource()));
            return source.equals(IncusClient.deviceSource(instance, readable))
                    ? List.of(of(hr), readable) : List.of(of(hr));
        }

        private static String containerPath(ImageDef.HostResource hr) {
            return resolveContainerPath(hr.getSource(), hr.getPath());
        }

        private static String hashedName(ImageDef.HostResource hr) {
            var containerPath = containerPath(hr);
            var suffix = "overlay".equals(hr.getMode()) ? "-lo" : "";
            var hash = java.util.HexFormat.of().formatHex(sha256(containerPath), 0, 4);
            var base = deviceName(containerPath);
            var room = 64 - suffix.length() - 1 - hash.length();
            return (base.length() > room ? base.substring(0, room) : base) + "-" + hash + suffix;
        }

        private static byte[] sha256(String text) {
            try {
                return java.security.MessageDigest.getInstance("SHA-256")
                        .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public static List<ImageDef.HostResource> collectEffective(ImageDef imageDef, Map<String, ImageDef> defs) {
        var result = new LinkedHashMap<String, ImageDef.HostResource>();
        for (var def : ImageDef.chain(imageDef, defs)) {
            for (var hr : def.getHostResources()) {
                var containerPath = resolveContainerPath(hr.getSource(), hr.getPath());
                result.put(containerPath, def.getProjectRoot() == null
                        ? new ImageDef.HostResource(hr.getSource(), hr.getPath(), hr.getMode())
                        : confineToProject(def, hr, containerPath));
            }
        }
        // On the effective list: a child may override a parent's system-path mount with copy.
        for (var hr : result.values()) requireAllowedMountTarget(hr);
        return new ArrayList<>(result.values());
    }

    /**
     * Top-level directories a {@code readonly} or {@code overlay} host resource must not be
     * mounted into. Devices are attached before the instance first boots (#828), so a mount there
     * would shadow the files the package manager, user creation, and boot-time services write:
     * the package-managed trees plus {@code /var}, {@code /run} and {@code /tmp}, and the kernel's
     * virtual filesystems. {@code copy} writes files rather than mounting, so it is not limited.
     */
    static final Set<String> FORBIDDEN_MOUNT_ROOTS = Set.of(
            "etc", "usr", "bin", "sbin", "lib", "lib64", "boot",
            "var", "run", "tmp", "proc", "sys", "dev");

    /** A host resource is mounted into a system directory, or its target is a path isx cannot use. */
    public static final class ForbiddenMountTargetException extends IllegalStateException {
        ForbiddenMountTargetException(String message) {
            super(message);
        }
    }

    /**
     * Refuses a mount target inside {@link #FORBIDDEN_MOUNT_ROOTS} or {@code /} itself, a line break
     * or NUL in any resource's target, and in an overlay's target the characters with a meaning in
     * its configuration ({@link #hasOverlayDelimiter}), whitespace at the end and a {@code ..} that
     * climbs above {@code /}. Enforced where a template is built, validated, or branched; not when an
     * existing instance starts, since it has been working with that mount and there is no rebuild on
     * that path. {@link #resolveContainerPath} stays without these checks, since the TUI shows a
     * template's paths with it, a refused template's included.
     */
    public static void requireAllowedMountTarget(ImageDef.HostResource hr) {
        var path = resolveContainerPath(hr.getSource(), hr.getPath());
        // Path.of refuses a NUL itself, quoting the path raw, so such a path goes to the refusal below.
        if (!"copy".equals(hr.getMode()) && path.indexOf('\0') < 0) {
            requireOutsideSystemDirectories(hr, Path.of(path).normalize());
        }
        if (hasLineBreakOrNul(path)) {
            throw new ForbiddenMountTargetException("Host-resource '" + shown(hr.getSource())
                    + "' has a line break or a NUL character in its path " + shown(path)
                    + ". Set its 'path' to one without them.");
        }
        if ("overlay".equals(hr.getMode()) && hasOverlayDelimiter(path)) {
            throw new ForbiddenMountTargetException("Host-resource '" + shown(hr.getSource())
                    + "' would be mounted (overlay) at " + shown(path) + ", which contains '|', ',', ':' or '\\'.\n"
                    + "  Those characters have a meaning in the settings of an overlay mount.\n"
                    + "  Choose a path without them, or use 'mode: readonly' or 'mode: copy'.");
        }
        if ("overlay".equals(hr.getMode()) && endsInWhitespace(path)) {
            throw new ForbiddenMountTargetException("Host-resource '" + shown(hr.getSource())
                    + "' would be mounted (overlay) at '" + shown(path) + "', which ends in whitespace.\n"
                    + "  The instance would mount it at the path without that whitespace after a restart.\n"
                    + "  Remove the whitespace from the end of its path.");
        }
        if ("overlay".equals(hr.getMode()) && climbsAboveRoot(path)) {
            throw new ForbiddenMountTargetException("Host-resource '" + shown(hr.getSource())
                    + "' would be mounted (overlay) at " + shown(path) + ", whose '..' climbs above '/'.\n"
                    + "  The overlay's own files would then be kept outside their directory in the instance.\n"
                    + "  Write the path without '..': " + shown(Path.of(path).normalize()) + ".");
        }
    }

    private static void requireOutsideSystemDirectories(ImageDef.HostResource hr, Path target) {
        var forbidden = target.getNameCount() == 0
                || FORBIDDEN_MOUNT_ROOTS.contains(target.getName(0).toString());
        if (!forbidden) return;
        throw new ForbiddenMountTargetException("Host-resource '" + shown(hr.getSource())
                + "' would be mounted (" + shown(hr.getMode()) + ") at " + shown(target) + ", a system directory.\n"
                + "  Host resources are attached before the instance boots, so a mount there hides files\n"
                + "  the package manager, user setup and boot services need. Mount it elsewhere (e.g. under\n"
                + "  /home/agentuser, /opt or /srv), or use 'mode: copy' to place files there instead.");
    }

    /**
     * A project-local template tried to reach a host path outside its project directory (#765).
     */
    public static final class HostPathOutsideProjectException extends IllegalStateException {
        HostPathOutsideProjectException(String message) {
            super(message);
        }
    }

    /**
     * Project-local templates arrive with whatever repository was cloned, so they may only
     * reference host paths inside that project: otherwise building in a cloned directory would
     * be enough to copy {@code ~/.ssh} into a container whose prime commands the same repository
     * controls. The check runs on real paths, so neither {@code ..} nor a symlink can escape,
     * and the source is rewritten to that absolute real path: a relative source would otherwise
     * be re-resolved against whatever directory a later branch is created from.
     */
    private static ImageDef.HostResource confineToProject(ImageDef def, ImageDef.HostResource hr,
                                                          String containerPath) {
        if (isUrl(hr.getSource())) {
            return new ImageDef.HostResource(hr.getSource(), hr.getPath(), hr.getMode());
        }
        var root = realPath(def.getProjectRoot());
        var resolved = root.resolve(expandHostTilde(hr.getSource()));
        var escape = findEscape(resolved, root, hr.getMode());
        if (escape != null) throw outsideProject(def, "host-resource '" + hr.getSource() + "'", escape);
        var real = realPathOfExistingPrefix(resolved, new int[1]);
        if (real == null) throw outsideProject(def, "host-resource '" + hr.getSource() + "'", UNRESOLVABLE);
        return new ImageDef.HostResource(real.toString(), containerPath,
                hr.getMode(), root.toString());
    }

    /**
     * Why {@code path} leaves {@code projectRoot}, or null if it stays inside: the check
     * {@link #collectEffective} applies to host-resources, for other host paths a project-local
     * template names (a {@code file://} base image).
     */
    private static String projectEscape(Path path, Path projectRoot) {
        return findEscape(path, realPath(projectRoot), null);
    }

    /**
     * A {@code file://} base image is a host path like any other: a project-local template may
     * only name one inside its project (#765). {@code isx build} runs this on every layer before
     * it creates anything, and the template check on the definition being written (#2095).
     */
    public static void requireConfinedBaseImages(ImageDef imageDef, Map<String, ImageDef> defs) {
        for (var def : ImageDef.chain(imageDef, defs)) {
            requireConfinedBaseImage(def, def.getImageUrl());
            requireConfinedBaseImage(def, def.getVmImageUrl());
        }
    }

    /** {@link #requireConfinedBaseImages} for one of {@code def}'s own image URLs. */
    public static void requireConfinedBaseImage(ImageDef def, String url) {
        if (def.getProjectRoot() == null || url == null || !url.regionMatches(true, 0, "file:", 0, 5)) return;
        var resolved = ImageDef.resolveImageUrl(url, def.getImageTag());
        String escape;
        try {
            escape = projectEscape(Path.of(java.net.URI.create(resolved)), def.getProjectRoot());
        } catch (IllegalArgumentException e) {
            escape = "is not an absolute file:// URL";
        }
        if (escape != null) throw outsideProject(def, "base image '" + resolved + "'", escape);
    }

    /**
     * A project-local template's local skill source ({@code ./dir} or {@code /dir}) as the real path
     * it reads, resolved against its project and confined to it (#2354). The host reads every
     * {@code SKILL.md} below, so a symlink anywhere in it must stay inside the project too.
     */
    public static String confinedSkillSource(ImageDef def, String source) {
        if (def.getProjectRoot() == null) return source;
        var root = realPath(def.getProjectRoot());
        var escape = skillSourceEscape(root, source);
        if (escape != null) throw outsideProject(def, "skill source '" + source + "'", escape);
        return realPathOfExistingPrefix(root.resolve(source).normalize(), new int[1]).toString();
    }

    /**
     * {@link #confinedSkillSource(ImageDef, String)} for a project-local tool ({@code .incus-spawn/tools/}),
     * which is as untrusted as a project-local template: {@code projectRoot} is its project.
     */
    public static String confinedSkillSource(String tool, Path projectRoot, String source) {
        var root = realPath(projectRoot);
        var escape = skillSourceEscape(root, source);
        if (escape != null) {
            throw new HostPathOutsideProjectException("Tool '" + shown(tool) + "' is project-local,\n"
                    + "  so the host paths it uses must stay inside the project directory " + shown(root) + ",\n"
                    + "  but skill source '" + shown(source) + "' " + shown(escape) + ".\n"
                    + "  A cloned repository must not be able to copy your files into an instance.\n"
                    + "  If you trust this tool, move it to ~/.config/incus-spawn/tools/ or a configured search path.");
        }
        return realPathOfExistingPrefix(root.resolve(source).normalize(), new int[1]).toString();
    }

    /** Why {@code source}, resolved against the real path {@code root}, reads outside it, or null. */
    private static String skillSourceEscape(Path root, String source) {
        var resolved = root.resolve(source).normalize();
        var escape = findEscape(resolved, root, "copy");
        if (escape != null) return escape;
        return realPathOfExistingPrefix(resolved, new int[1]) == null ? UNRESOLVABLE : null;
    }

    public static HostPathOutsideProjectException outsideProject(ImageDef def, String what, String escape) {
        return new HostPathOutsideProjectException("Template '" + shown(def.getName()) + "' is project-local ("
                + shown(def.getSource()) + "),\n"
                + "  so the host paths it uses must stay inside the project directory "
                + shown(realPath(def.getProjectRoot())) + ",\n"
                + "  but " + shown(what) + " " + shown(escape) + ".\n"
                + "  A cloned repository must not be able to copy or mount your files into an instance.\n"
                + "  If you trust this template, move it to " + ImageDef.userImagesDir()
                + " or a configured search path.");
    }

    /**
     * Re-checks a resource confined by {@link #confineToProject} right before it is used: the
     * project is a working tree, and a later {@code git pull} can turn a checked directory into
     * a symlink pointing anywhere.
     */
    static void verifyConfined(ImageDef.HostResource hr) {
        if (hr.getConfinedTo() == null) return;
        var escape = findEscape(Path.of(hr.getSource()), Path.of(hr.getConfinedTo()), hr.getMode());
        if (escape != null) {
            throw new HostPathOutsideProjectException("The host resource " + shown(hr.getSource())
                    + " comes from a project-local template, so it must stay inside " + shown(hr.getConfinedTo())
                    + ", but it " + shown(escape) + ".");
        }
    }

    /** Why {@code path} is not confined to {@code root} (already a real path), or null if it is. */
    private static String findEscape(Path path, Path root, String mode) {
        var real = realPathOfExistingPrefix(path, new int[1]);
        if (real == null) return UNRESOLVABLE;
        if (!real.startsWith(root)) return "resolves to " + real;
        // Mounts are safe from symlinks further down: those resolve inside the container. A copy
        // is made by the host, which follows a file symlink and pushes the file it points to.
        if ("copy".equals(mode) && Files.isDirectory(real)) {
            try (var stream = Files.walk(real)) {
                for (var p : (Iterable<Path>) stream::iterator) {
                    if (!Files.isSymbolicLink(p)) continue;
                    var target = realPathOfExistingPrefix(p, new int[1]);
                    if (target == null) return "contains " + real.relativize(p) + ", which " + UNRESOLVABLE;
                    if (!target.startsWith(root)) {
                        return "contains " + real.relativize(p) + ", a symlink to " + target;
                    }
                }
            } catch (IOException | java.io.UncheckedIOException e) {
                return "could not be checked for symlinks (" + e.getMessage() + ")";
            }
        }
        return null;
    }

    /**
     * A value from a definition, quoted in an error or a build note: one line that cannot drive a terminal. The
     * line breaks in these messages are isx's own advice, and a project-local template's source
     * or path must not add one that reads as isx's (#1133).
     */
    private static String shown(Object value) {
        return OutputFormat.oneLine(String.valueOf(value));
    }

    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static final String UNRESOLVABLE = "could not be resolved (a symlink loop, or too many symlinks)";

    /** The kernel's own limit on symlinks followed while resolving one path (ELOOP). */
    private static final int MAX_SYMLINK_HOPS = 40;

    /**
     * The real path {@code path} would have: the longest existing prefix resolved through its
     * symlinks, with the rest appended. Dangling symlinks are followed to where they point, so a
     * link to a host path that does not exist yet cannot pass as a path inside the project.
     * Returns null when that takes more than {@link #MAX_SYMLINK_HOPS} symlinks: an unresolved
     * path must never be mistaken for its lexical, inside-the-project-looking self. {@code hops}
     * counts symlinks only (shared across the recursion); walking up missing parents is bounded
     * by the path's length.
     */
    private static Path realPathOfExistingPrefix(Path path, int[] hops) {
        path = path.toAbsolutePath();
        try {
            return path.toRealPath();
        } catch (IOException ignored) {
            // Does not exist (yet), or is a dangling symlink: resolve what does exist.
        }
        if (Files.isSymbolicLink(path)) {
            if (++hops[0] > MAX_SYMLINK_HOPS) return null;
            try {
                return realPathOfExistingPrefix(path.resolveSibling(Files.readSymbolicLink(path)), hops);
            } catch (IOException e) {
                return null;
            }
        }
        var parent = path.getParent();
        if (parent == null) return path;
        var realParent = realPathOfExistingPrefix(parent, hops);
        if (realParent == null) return null;
        var name = path.getFileName().toString();
        if (name.equals("..")) return realParent.getParent() != null ? realParent.getParent() : realParent;
        if (name.equals(".")) return realParent;
        return realParent.resolve(name);
    }

    private static boolean isUrl(String source) {
        return source.startsWith("http://") || source.startsWith("https://");
    }

    /**
     * Attach the disk devices of a build's {@code readonly} and {@code overlay} resources. Call it
     * while the build instance is still stopped (#828): a device present at start gets its own PCIe
     * root port on a VM, while one hot-plugged into a running VM takes one of only 8 spare hotplug
     * slots, which repo references need. A VM also mounts boot-time devices before incus-agent
     * serves its first exec, so nothing has to wait for them to appear.
     *
     * <p>Quiet, because it runs inside the launch step's progress line. {@link #applyForBuild}
     * reports each resource once the instance is up. A missing source is skipped rather than
     * attached, since Incus refuses to start an instance with a missing {@code source} path.
     */
    public static void attachBuildDevices(IncusClient incus, String container,
                                          List<ImageDef.HostResource> resources, MachineType machineType) {
        var names = HostDeviceNames.of(resources);
        for (var hr : resources) {
            verifyConfined(hr);
            if (!sourceExists(hr)) continue;
            switch (effectiveMode(hr, machineType)) {
                case "readonly" -> addDevice(incus, container, names.of(hr),
                        readonlyDevice(hr, machineType, resolveContainerPath(hr.getSource(), hr.getPath())));
                case "overlay" -> {
                    requireOverlaySupported(hr);
                    addDevice(incus, container, names.of(hr), readonlyDevice(hr, machineType,
                            overlayDir(resolveContainerPath(hr.getSource(), hr.getPath())) + "/lower"));
                }
                default -> {}
            }
        }
    }

    /**
     * The in-guest half of a build's host resources, after {@link #attachBuildDevices} and start:
     * {@code copy} pushes the files, {@code overlay} mounts the overlay over its already-attached
     * lower directory, and each resource is reported.
     */
    public static void applyForBuild(IncusClient incus, Container container, List<ImageDef.HostResource> resources,
                                      MachineType machineType) {
        var overlayEntries = new ArrayList<ImageDef.HostResource>();
        for (var hr : resources) {
            verifyConfined(hr);
            switch (effectiveMode(hr, machineType)) {
                case "copy" -> {
                    noteVmCopyFallback(hr);
                    applyCopy(container, hr);
                }
                case "readonly" -> {
                    if (warnIfMissing(hr)) continue;
                    noteReadonlyMounted(hr);
                }
                case "overlay" -> {
                    requireOverlaySupported(hr);
                    applyOverlay(container, hr);
                    overlayEntries.add(hr);
                }
                default -> BuildOutput.warn(format("The host resource %s is skipped: its mode '%s' is not one isx knows.",
                                line(hr.getSource()), line(hr.getMode())),
                        "Set its mode to copy, readonly or overlay in the template's definition.");
            }
        }
        if (!overlayEntries.isEmpty()) {
            installOverlayService(container, overlayEntries);
        }
    }

    /**
     * Removes disk devices whose host source path no longer exists, reading the host-resource list
     * from an already-fetched instance and reporting each removed device to {@code out}. A device
     * that read does not hold, one an earlier start removed, is not removed again, and the rest go
     * in one write, since each removal is a read and a write of the instance.
     */
    public static void removeStaleDevices(IncusClient incus, InstanceName container,
                                          JqValue instanceMetadata, Output out) {
        var hrJson = instanceMetadata.getField("config").pathText(Metadata.HOST_RESOURCES, "");
        var resources = deserialize(hrJson, out);
        var names = HostDeviceNames.of(resources);
        var stale = new LinkedHashSet<String>();
        // Each says the instance starts without it, so it is said once the removal has been made
        var warnings = new ArrayList<Runnable>();
        for (var hr : resources) {
            if ("copy".equals(hr.getMode())) continue;
            try {
                verifyConfined(hr);
            } catch (HostPathOutsideProjectException e) {
                stale.addAll(names.stale(hr, instanceMetadata));
                warnings.add(() -> out.warn(lines(e.getMessage()), format("%s starts without it.", container)));
                continue;
            }
            var expandedSource = expandHostTilde(hr.getSource());
            if (!Files.exists(Path.of(expandedSource))) {
                stale.addAll(names.stale(hr, instanceMetadata));
                warnings.add(() -> out.warn(format("The host resource %s is no longer on the host, so %s starts without it.",
                                line(hr.getSource()), container),
                        "A branch made after it is back mounts it again."));
            }
        }
        removeHeldDevices(incus, container.value(), instanceMetadata, stale);
        warnings.forEach(Runnable::run);
    }

    /**
     * Refuses to branch from a template whose stored host resources include a mount target that
     * is no longer allowed, before anything is copied. Such a template predates the rule, so the
     * error says a rebuild is what fixes it.
     */
    public static void requireBranchableTemplate(IncusClient incus, String template) {
        requireBranchableTemplateJson(template, incus.configGet(template, Metadata.HOST_RESOURCES));
    }

    /** As {@link #requireBranchableTemplate(IncusClient, String)}, from an already-fetched instance. */
    public static void requireBranchableTemplate(String template, JqValue instance) {
        requireBranchableTemplateJson(template, instance == null ? ""
                : instance.path("config").path(Metadata.HOST_RESOURCES).asText(""));
    }

    private static void requireBranchableTemplateJson(String template, String hostResourcesJson) {
        try {
            deserialize(hostResourcesJson)
                    .forEach(HostResourceSetup::requireAllowedMountTarget);
        } catch (ForbiddenMountTargetException e) {
            throw notBranchable(template, e.getMessage());
        } catch (IllegalArgumentException e) {
            // Path.of's refusal quotes the raw path.
            throw notBranchable(template, shown(e.getMessage()));
        }
    }

    private static ForbiddenMountTargetException notBranchable(String template, String why) {
        return new ForbiddenMountTargetException("Cannot branch from '" + template + "': "
                + why + "\n  Fix the template definition, then rebuild it with 'isx build "
                + template + "'.");
    }

    /**
     * Re-attach a template's host resources to a new branch, while it is still stopped, in the
     * branch's one write (#3375). A mount target that is no longer allowed
     * ({@link #requireAllowedMountTarget}) fails the branch before anything is written: the
     * template was built before the rule existed, and a rebuild reports how to fix it.
     *
     * <p>{@code instance} is the read {@code update} is written against: each device of a
     * resource that read holds is removed, and attached again when its source is still there.
     *
     * @return what to report once the write is made, in the resources' order
     */
    public static List<Runnable> planForInstance(InstanceName container, List<ImageDef.HostResource> resources,
                                                 MachineType machineType, JqValue instance, InstanceUpdate update) {
        resources.forEach(HostResourceSetup::requireAllowedMountTarget);
        var names = HostDeviceNames.of(resources);
        var reports = new ArrayList<Runnable>();
        for (var hr : resources) {
            if (!"copy".equals(hr.getMode())) {
                try {
                    verifyConfined(hr);
                } catch (HostPathOutsideProjectException e) {
                    removeHeld(names.held(hr), instance, update);
                    reports.add(() -> BuildOutput.warn(lines(e.getMessage()), format("%s is made without it.", container)));
                    continue;
                }
            }
            switch (effectiveMode(hr, machineType)) {
                case "readonly" -> {
                    removeHeld(names.held(hr), instance, update);
                    if (!sourceExists(hr)) {
                        reports.add(() -> warnIfMissing(hr));
                        continue;
                    }
                    update.replaceDevice(names.of(hr), CONFINED, readonlyDevice(hr, machineType, resolveContainerPath(hr.getSource(), hr.getPath())));
                    reports.add(() -> noteReadonlyMounted(hr));
                }
                case "overlay" -> {
                    requireOverlaySupported(hr);
                    removeHeld(names.held(hr), instance, update);
                    if (!sourceExists(hr)) {
                        reports.add(() -> warnIfMissing(hr));
                        continue;
                    }
                    update.replaceDevice(names.of(hr), CONFINED, readonlyDevice(hr, machineType,
                            overlayDir(resolveContainerPath(hr.getSource(), hr.getPath())) + "/lower"));
                }
                case "copy" -> reports.add(() -> noteVmCopyFallback(hr)); // already baked into the template
            }
        }
        return reports;
    }

    /** Removes from {@code instance} the devices of {@code names} that read holds. */
    private static void removeHeld(java.util.Collection<String> names, JqValue instance, InstanceUpdate update) {
        for (var name : names) {
            if (!instance.path("devices").path(name).isMissingNode()) update.removeDevice(name);
        }
    }

    /**
     * Removes {@code names} in one write, leaving out those {@code instance} does not hold, which
     * must be a read made since anything else changed the devices.
     */
    private static void removeHeldDevices(IncusClient incus, String container, JqValue instance,
                                          java.util.Collection<String> names) {
        var held = names.stream()
                .filter(name -> !instance.path("devices").path(name).isMissingNode())
                .toList();
        if (!held.isEmpty()) incus.devicesRemoveAll(container, held);
    }

    /**
     * Takes the build's host resources off {@code container}: unmounts each overlay in the guest,
     * then detaches every device in one write, or one by one when that write fails, so one stuck
     * device does not keep the rest attached. A failed unmount is warned and its device is still
     * detached. Returns the names of the devices still attached, each already warned about.
     */
    public static List<String> removeBuildDevices(IncusClient incus, String container, List<ImageDef.HostResource> resources) {
        var names = HostDeviceNames.of(resources);
        var toRemove = new LinkedHashMap<String, ImageDef.HostResource>();
        for (var hr : resources) {
            if ("copy".equals(hr.getMode())) continue;
            if ("overlay".equals(hr.getMode())) {
                try {
                    var containerPath = resolveContainerPath(hr.getSource(), hr.getPath());
                    GuestExec.in(incus, container).unbounded(GuestExec.BUILD_STEP).root("umount", containerPath).captureEnds();
                } catch (Exception e) {
                    BuildOutput.warn(format("Could not unmount the host resource %s from the build: %s",
                            line(hr.getSource()), line(e.getMessage())));
                }
            }
            toRemove.put(names.of(hr), hr);
        }
        if (toRemove.isEmpty()) return List.of();
        try {
            incus.devicesRemoveAll(container, toRemove.keySet());
            return List.of();
        } catch (Exception batch) {
            if (toRemove.size() == 1) {
                warnNotDetached(toRemove.values().iterator().next(), batch);
                return List.copyOf(toRemove.keySet());
            }
            var attached = new ArrayList<String>();
            for (var device : toRemove.entrySet()) {
                try {
                    incus.deviceRemove(container, device.getKey());
                } catch (Exception e) {
                    attached.add(device.getKey());
                    warnNotDetached(device.getValue(), e);
                }
            }
            return attached;
        }
    }

    private static void warnNotDetached(ImageDef.HostResource hr, Exception e) {
        BuildOutput.warn(format("Could not detach the host resource %s from the build: %s",
                line(hr.getSource()), line(e.getMessage())));
    }

    public static String serialize(List<ImageDef.HostResource> resources) {
        var mapper = Jjq.mapper();
        var array = JqArray.arrayBuilder();
        for (var hr : resources) {
            array.add(mapper.toJqValue(hr));
        }
        return array.build().toJsonString();
    }

    public static List<ImageDef.HostResource> deserialize(String json) {
        return deserialize(json, BuildOutput.bound());
    }

    /** As above, reporting a list it cannot parse to {@code out}. */
    static List<ImageDef.HostResource> deserialize(String json, Output out) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var mapper = Jjq.mapper();
            var result = new java.util.ArrayList<ImageDef.HostResource>();
            for (var e : JqValues.parseStrict(json).asList()) {
                result.add(mapper.fromJqValue(e, ImageDef.HostResource.class));
            }
            return result;
        } catch (RuntimeException e) {
            out.warn(format("Could not read the host resources the template recorded, so they are skipped: %s",
                    line(Jjq.brief(e))));
            return List.of();
        }
    }

    /**
     * VMs cannot mount individual files as disk devices (only directories).
     * Fall back to copy mode for file-level readonly/overlay host resources.
     */
    private static String effectiveMode(ImageDef.HostResource hr, MachineType machineType) {
        if (machineType == MachineType.CONTAINER || "copy".equals(hr.getMode())) return hr.getMode();
        var expandedSource = expandHostTilde(hr.getSource());
        if (Files.exists(Path.of(expandedSource)) && !Files.isDirectory(Path.of(expandedSource))) {
            return "copy";
        }
        return hr.getMode();
    }

    private static void noteVmCopyFallback(ImageDef.HostResource hr) {
        if (!"copy".equals(hr.getMode())) {
            BuildOutput.note(format("VM: falling back to copy mode for file %s", line(hr.getSource())));
        }
    }

    private static void noteReadonlyMounted(ImageDef.HostResource hr) {
        BuildOutput.note(format("Mounted %s -> %s (readonly)",
                line(hr.getSource()), line(resolveContainerPath(hr.getSource(), hr.getPath()))));
    }

    private static boolean sourceExists(ImageDef.HostResource hr) {
        return Files.exists(Path.of(expandHostTilde(hr.getSource())));
    }

    /** Warns and returns true when the resource's host source is gone, so the caller skips it. */
    private static boolean warnIfMissing(ImageDef.HostResource hr) {
        if (sourceExists(hr)) return false;
        BuildOutput.warn(format("The host resource %s is not on the host, so it is skipped.", line(hr.getSource())));
        return true;
    }

    private static void requireOverlaySupported(ImageDef.HostResource hr) {
        if (Platform.isMacOS()) {
            throw new IllegalStateException(
                    "Host-resource '" + shown(hr.getSource()) + "' uses overlay mode, which is not yet supported on macOS.\n"
                    + "  Change the mode to 'readonly' in your image definition to mount it read-only,\n"
                    + "  or remove the host-resource entry to skip it entirely.\n"
                    + "  Tracking: https://github.com/Sanne/incus-spawn/issues/157");
        }
    }

    // --- Private helpers ---

    private static void applyCopy(Container container, ImageDef.HostResource hr) {
        var containerPath = resolveContainerPath(hr.getSource(), hr.getPath());
        var parentDir = containerPath.contains("/")
                ? containerPath.substring(0, containerPath.lastIndexOf('/'))
                : "/";

        if (isUrl(hr.getSource())) {
            try {
                var cache = new DownloadCache();
                var downloaded = cache.download(hr.getSource(), null);
                container.exec("mkdir", "-p", parentDir);
                container.filePush(downloaded.toString(), containerPath);
                container.chown(containerPath, "agentuser:agentuser");
                chownHomeParents(container, containerPath);
                BuildOutput.note(format("Copied %s -> %s", line(hr.getSource()), line(containerPath)));
            } catch (IOException e) {
                BuildOutput.warn(format("Could not download the host resource %s, so it is skipped: %s",
                        line(hr.getSource()), line(e.getMessage())));
            }
        } else {
            if (warnIfMissing(hr)) return;
            var expandedSource = expandHostTilde(hr.getSource());
            var sourcePath = Path.of(expandedSource);
            container.exec("mkdir", "-p", parentDir);
            if (Files.isDirectory(sourcePath)) {
                container.filePushDirectory(expandedSource, containerPath);
            } else {
                container.filePush(expandedSource, containerPath);
            }
            container.chown(containerPath, "agentuser:agentuser");
            chownHomeParents(container, containerPath);
            BuildOutput.note(format("Copied %s -> %s", line(hr.getSource()), line(containerPath)));
        }
    }

    /** Who gets a host resource: {@link #verifyConfined} runs on each before its device is made. */
    private static final HostShare CONFINED = HostShare.withAny("a project's own source is confined to the project,"
            + " and any other is one the user's own template shares, read-only, with every template built on it");

    private static void addDevice(IncusClient incus, String container, String name, Map<String, String> device) {
        var props = device.entrySet().stream().filter(e -> !e.getKey().equals("type"))
                .map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        incus.deviceAdd(container, name, device.get("type"), CONFINED, props);
    }

    /**
     * A disk device mounting the resource's host source read-only at {@code path}: a readonly
     * resource's own path, or an overlay's read-only lower layer, which is pure device config, so
     * it is attached before start.
     */
    private static Map<String, String> readonlyDevice(ImageDef.HostResource hr, MachineType machineType, String path) {
        var args = new ArrayList<>(List.of(
                "source=" + translateForVm(expandHostTilde(hr.getSource())),
                "path=" + path,
                "readonly=true"));
        addShiftIfSupported(args, machineType, expandHostTilde(hr.getSource()));
        var device = new LinkedHashMap<String, String>();
        device.put("type", "disk");
        for (var arg : args) {
            int eq = arg.indexOf('=');
            device.put(arg.substring(0, eq), arg.substring(eq + 1));
        }
        return device;
    }

    private static void applyOverlay(Container container, ImageDef.HostResource hr) {
        if (warnIfMissing(hr)) return;
        var containerPath = resolveContainerPath(hr.getSource(), hr.getPath());
        var oDir = overlayDir(containerPath);
        var lowerDir = oDir + "/lower";
        var upperDir = oDir + "/upper";
        var workDir = oDir + "/work";

        container.exec("mkdir", "-p", upperDir, workDir, containerPath);
        container.exec("chown", "agentuser:agentuser", upperDir);
        chownHomeParents(container, containerPath);

        // The lower device was attached before start, so it is mounted by now: containers get it
        // at start, and a VM's incus-agent mounts boot-time shares before serving any exec. But the
        // agent only logs a share it fails to mount, and an overlay over the empty mount point would
        // silently hide the host content, so check (without waiting) in the same exec. A template
        // derived from one with overlays boots with the parent's overlay service, which has already
        // mounted this overlay; stacking a second one would leave one behind at removal.
        var mountResult = container.exec("sh", "-c",
                "mountpoint -q \"$1\" || { echo \"$1 is not mounted\" >&2; exit 1; }; "
                + "[ \"$(findmnt -n -o FSTYPE --mountpoint \"$4\")\" = overlay ] && exit 0; "
                + "mount -t overlay overlay -o \"lowerdir=$1,upperdir=$2,workdir=$3,metacopy=off\" \"$4\"",
                "sh", lowerDir, upperDir, workDir, containerPath);
        if (!mountResult.success()) {
            BuildOutput.warn(format("Could not mount the host resource %s as an overlay, so it is skipped: %s",
                    line(hr.getSource()), line(mountResult.stderr())));
            return;
        }

        BuildOutput.note(format("Mounted %s -> %s (overlay)", line(hr.getSource()), line(containerPath)));
    }

    private static void chownHomeParents(Container container, String containerPath) {
        var homePath = Path.of("/home/agentuser");
        var normalized = Path.of(containerPath).normalize();
        if (!normalized.startsWith(homePath) || normalized.equals(homePath)) return;
        var chown = new ArrayList<String>(List.of("chown", "agentuser:agentuser"));
        var path = normalized.getParent();
        while (path != null && path.startsWith(homePath) && !path.equals(homePath)) {
            chown.add(path.toString());
            path = path.getParent();
        }
        // One exec for every parent, rather than one each
        if (chown.size() > 2) container.exec(chown.toArray(String[]::new));
    }

    private static void installOverlayService(Container container, List<ImageDef.HostResource> overlayResources) {
        var confLines = new StringBuilder();
        for (var hr : overlayResources) {
            var containerPath = resolveContainerPath(hr.getSource(), hr.getPath());
            var oDir = overlayDir(containerPath);
            confLines.append(oDir).append("/lower|")
                    .append(oDir).append("/upper|")
                    .append(oDir).append("/work|")
                    .append(containerPath).append("\n");
        }

        var script = "#!/bin/bash\n" +
                "while IFS='|' read -r lower upper work target; do\n" +
                "    [ -d \"$lower\" ] || continue\n" +
                // Never a second overlay on a target that already holds one
                "    mountpoint -q \"$target\" && continue\n" +
                "    mkdir -p \"$upper\" \"$work\" \"$target\"\n" +
                "    chown agentuser:agentuser \"$upper\"\n" +
                "    mount -t overlay overlay -o \"lowerdir=$lower,upperdir=$upper,workdir=$work,metacopy=off\" \"$target\"\n" +
                "done < " + OVERLAY_CONF;

        var service = "[Unit]\n" +
                "Description=incus-spawn overlay mounts\n" +
                "DefaultDependencies=no\n" +
                // In a VM the lower layers are virtiofs shares that incus-agent mounts before it
                // signals ready (Type=notify); without this the overlay can win the race and cover
                // an empty lower dir. Containers have no such unit, so the ordering is a no-op there.
                "After=local-fs.target incus-agent.service\n" +
                "Before=multi-user.target\n" +
                "\n" +
                "[Service]\n" +
                "Type=oneshot\n" +
                "ExecStart=" + OVERLAY_SCRIPT + "\n" +
                "RemainAfterExit=yes\n" +
                "\n" +
                "[Install]\n" +
                "WantedBy=multi-user.target";

        // One exec for the whole service, which stops at its first failure as each write did
        container.sh("set -e\n"
                + "mkdir -p /etc/incus-spawn\n"
                + Container.writeFileScript(OVERLAY_CONF, confLines.toString()) + "\n"
                + Container.writeFileScript(OVERLAY_SCRIPT, script) + "\n"
                + "chmod +x " + Container.shellQuote(OVERLAY_SCRIPT) + "\n"
                + Container.writeFileScript(OVERLAY_SERVICE, service) + "\n"
                + "systemctl enable incus-spawn-overlays.service")
                .assertSuccess("Failed to install the overlay mount service in the build");
    }
}
