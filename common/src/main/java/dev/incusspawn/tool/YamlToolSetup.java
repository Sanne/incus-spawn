package dev.incusspawn.tool;

import dev.incusspawn.FileTrees;
import dev.incusspawn.Platform;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.DeviceNames;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;

/**
 * Adapts a {@link ToolDef} (parsed from YAML) into a {@link ToolSetup}
 * that can be executed by the build system.
 */
public class YamlToolSetup implements ToolSetup {

    private final ToolDef def;
    private final DownloadCache downloadCache;
    private final dev.incusspawn.config.AccountShape accountShape;

    public YamlToolSetup(ToolDef def) {
        this(def, null);
    }

    YamlToolSetup(ToolDef def, DownloadCache downloadCache) {
        this.def = def;
        this.downloadCache = downloadCache;
        this.accountShape = dev.incusspawn.config.AccountShape.declaredBy(def.getProxy());
    }

    private DownloadCache downloadCache() {
        return downloadCache != null ? downloadCache : new DownloadCache();
    }

    public ToolDef toolDef() { return def; }

    @Override
    public dev.incusspawn.config.AccountShape accountShape() {
        return accountShape;
    }

    @Override
    public String name() {
        return def.getName();
    }

    @Override
    public String description() {
        return def.getDescription();
    }

    @Override
    public String agentNote() {
        return def.getAgentNote();
    }

    @Override
    public dev.incusspawn.config.ImageDef.SkillsDef skills() {
        return def.getSkills();
    }

    @Override
    public java.util.List<McpServer> mcpServers(java.util.Map<String, String> resolvedParams) {
        return def.getMcp().stream().filter(e -> e.getForEach() == null).map(e -> McpServer.of(e, resolvedParams)).toList();
    }

    @Override
    public java.util.List<ToolDef.McpEntry> mcpForEach() {
        return def.getMcp().stream().filter(e -> e.getForEach() != null).toList();
    }

    @Override
    public ToolDef.ProxyDef proxy() {
        return def.getProxy();
    }

    @Override
    public String feature() {
        return def.getFeature();
    }

    /**
     * The declared {@code architectures}, else what the downloads say: when every download is for
     * an architecture and none is for {@code arch}, the tool has no distribution there.
     */
    @Override
    public String unsupportedOn(String arch) {
        var declared = def.getArchitectures();
        if (!declared.isEmpty()) {
            return declared.contains(arch) ? null : "supports only " + String.join(" and ", declared.stream().distinct().toList());
        }
        var downloads = def.getDownloads();
        if (downloads.isEmpty() || downloads.stream().anyMatch(dl -> dl.getArch() == null || dl.getArch().equals(arch))) {
            return null;
        }
        return "has downloads only for "
                + String.join(" and ", downloads.stream().map(ToolDef.DownloadEntry::getArch).distinct().toList());
    }

    @Override
    public java.util.List<String> packages() {
        return def.getPackages();
    }

    /** The download entries {@link #install} fetches for {@code arch} that carry a checksum. */
    @Override
    public java.util.List<DownloadCache.Pinned> pinnedDownloads(String arch) {
        var pinned = new java.util.ArrayList<DownloadCache.Pinned>();
        for (var dl : def.getDownloads()) {
            if (dl.getArch() != null && !dl.getArch().equals(canonicalArch(arch))) continue;
            if (!hasText(dl.getUrl()) || !hasText(dl.getSha256())) continue;
            pinned.add(new DownloadCache.Pinned(dl.getUrl(), dl.getSha256()));
        }
        return pinned;
    }

    @Override
    public java.util.List<dev.incusspawn.config.ImageDef.PackageRepo> packageRepos() {
        return def.getPackageRepos();
    }

    @Override
    public java.util.List<String> requires() {
        return def.getRequires().stream()
            .map(ToolDef.ToolRef::getName)
            .toList();
    }

    @Override
    public java.util.Map<String, ToolDef.ParameterDef> parameters() {
        return def.getParameters();
    }

    @Override
    public ToolDef.Resources resources() {
        return def.getResources();
    }

    @Override
    public java.util.List<ToolDef.ActionEntry> actions() {
        return def.getActions();
    }

    @Override
    public java.util.List<EnvEntry> envEntries(java.util.Map<String, String> resolvedParams) {
        return def.getEnv().stream()
                .map(e -> e.withSubstitution(s -> ParameterSubstitutor.substitute(s, resolvedParams)))
                .toList();
    }

    /**
     * Only the declared placeholders this tool sets through {@code env:}: a start replaces a
     * variable the build set, so any other name could only be a typo, which would silently keep
     * the static placeholder -- or another tool's variable ({@code PATH}, {@code LD_PRELOAD}),
     * which a proof would clobber in every login shell. {@link ToolDefValidator} reports either.
     */
    @Override
    public java.util.List<dev.incusspawn.proxy.ProofToken.Placeholder> placeholders() {
        var exported = new java.util.HashSet<>(placeholderCandidates(def));
        var own = new java.util.ArrayList<dev.incusspawn.proxy.ProofToken.Placeholder>();
        for (var placeholder : declaredPlaceholders()) {
            if (exported.contains(placeholder.env())) {
                own.add(placeholder);
            } else {
                dev.incusspawn.Warnings.warn("The tool " + name() + " declares " + placeholder.env()
                        + " as a credential placeholder but does not export it, so the proxy does not add that credential.");
            }
        }
        return own;
    }

    /**
     * The variables {@code def} sets outright -- a placeholder's value is all the variable holds,
     * never a part prepended or appended to one, as {@code PATH} is.
     */
    static java.util.List<String> placeholderCandidates(ToolDef def) {
        return def.getEnv().stream()
                .filter(e -> e.getStrategy() == EnvEntry.Strategy.SET || e.getStrategy() == EnvEntry.Strategy.SET_IF_UNSET)
                .map(EnvEntry::getName).toList();
    }

    /** Every placeholder the {@code proxy:} entry declares, exported or not. */
    java.util.List<dev.incusspawn.proxy.ProofToken.Placeholder> declaredPlaceholders() {
        return ToolSetup.super.placeholders();
    }

    @Override
    public void install(Container container, java.util.Map<String, String> resolvedParams) {
        // The name, as the build's Tools line and its Verifying lines show it: a description is a
        // sentence of its own ("Terminal multiplexer with ..."), which read as a second name (#2542)
        BuildOutput.stepStart("Installing " + def.getName());

        // Packages are installed in bulk by BuildCommand before tool.install() is called.

        // The build refused this before creating anything; should one reach it anyway, the packages
        // are already in, but none of the downloads, scripts or files run
        var containerArch = canonicalArch(container.getArchitecture());
        var unsupported = unsupportedOn(containerArch);
        if (unsupported != null) {
            throw new IllegalStateException("Tool '" + def.getName() + "' " + unsupported
                    + ", and this instance is " + containerArch);
        }

        // 1. Downloads — fetch on host, then copy and/or extract into the container
        for (var dl : def.getDownloads()) {
            if (dl.getArch() != null && !dl.getArch().equals(containerArch)) {
                continue;
            }
            BuildOutput.stepProgress("downloading " + fileName(dl.getUrl()));
            processDownload(dl, container);
        }

        // 2. Shell commands as root, then 3. as agentuser (with parameter substitution)
        runScripts(container, "", def.getRun(), def.getRunAsUser(), resolvedParams);

        // 4. Files (with parameter substitution in path and content), each replaced or, with
        // merge: json, deep-merged into the JSON already there
        for (var file : def.getFiles()) {
            var path = ParameterSubstitutor.substitute(file.getPath(), resolvedParams);
            var content = ParameterSubstitutor.substitute(file.getContent(), resolvedParams);
            if (file.mergesJson()) {
                BuildOutput.stepProgress("merging into " + path);
                content = JsonFileMerge.contentFor(container, def.getName(), path, content);
            } else {
                BuildOutput.stepProgress("writing " + path);
            }
            container.writeFile(path, content);
            if (file.getOwner() != null && !file.getOwner().isEmpty()) {
                chownWithParents(container, path, file.getOwner());
            }
        }

        // 5. Environment variables are collected centrally by BuildCommand
        // and written to /etc/profile.d/isx-env.sh — see envEntries().

        // 6. Verification runs later, from ToolVerifier: a verify often needs another tool's
        // environment (Maven needs the JDK's JAVA_HOME), which exists only once every tool is
        // installed and isx-env.sh is written.

        BuildOutput.stepDone();
    }

    /**
     * A {@code reconfigure:} section's steps alone, when the definition has one: a child template's
     * change of a reconfigurable parameter then fetches, extracts and writes nothing else (#2829).
     * Without one, the whole install runs again.
     */
    @Override
    public void reconfigure(Container container, java.util.Map<String, String> resolvedParams) {
        var steps = def.getReconfigure();
        if (steps == null) {
            install(container, resolvedParams);
            return;
        }
        BuildOutput.stepStart("Configuring " + def.getName());
        runScripts(container, "reconfigure.", steps.getRun(), steps.getRunAsUser(), resolvedParams);
        BuildOutput.stepDone();
    }

    /** {@code run} as root, then {@code runAsUser} as agentuser, each substituted; {@code section} prefixes their keys in the build log. */
    private void runScripts(Container container, String section, java.util.List<String> run,
                            java.util.List<String> runAsUser, java.util.Map<String, String> resolvedParams) {
        for (var script : run) {
            var substituted = ParameterSubstitutor.substitute(script, resolvedParams);
            BuildOutput.stepProgress(firstLine(substituted));
            container.runDeclared("tool '" + def.getName() + "' " + section + "run", substituted,
                    "Failed to run setup for " + def.getName());
        }
        for (var script : runAsUser) {
            var substituted = ParameterSubstitutor.substitute(script, resolvedParams);
            BuildOutput.stepProgress(firstLine(substituted));
            container.runDeclaredAsUser("tool '" + def.getName() + "' " + section + "run_as_user", "agentuser", substituted,
                    "Failed to run user setup for " + def.getName());
        }
    }

    @Override
    public boolean verifyAsRoot() {
        return def.isVerifyAsRoot();
    }

    @Override
    public String verifyCommand(java.util.Map<String, String> resolvedParams) {
        var verify = def.getVerify();
        if (verify == null || verify.isBlank()) return null;
        return ParameterSubstitutor.substitute(verify, resolvedParams);
    }

    private static String firstNonBlankLine(String text) {
        if (text == null) return "";
        return text.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
    }

    private static String firstLine(String script) {
        var line = firstNonBlankLine(script);
        return line.length() > 60 ? line.substring(0, 59) + "…" : line;
    }

    /** The last path segment of {@code url}, for the progress line. Plain string work, never parsing:
     *  a malformed URL must still reach {@code DownloadCache}, whose error names the tool. */
    static String fileName(String url) {
        if (url == null) return "";
        var end = url.length();
        for (var c : new char[] {'?', '#'}) {
            var i = url.indexOf(c);
            if (i >= 0 && i < end) end = i;
        }
        var path = url.substring(0, end);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        var name = path.substring(path.lastIndexOf('/') + 1);
        return name.isEmpty() ? url : name;
    }

    static String canonicalArch(String arch) {
        return switch (arch) {
            case "amd64", "x86_64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> arch;
        };
    }

    private void processDownload(ToolDef.DownloadEntry dl, Container container) {
        try {
            var hasDestinationFile = hasText(dl.getDestinationFile());
            var hasExtract = hasText(dl.getExtract());
            if (!hasDestinationFile && !hasExtract) {
                throw new IllegalArgumentException("Download entry for " + def.getName()
                        + " must set extract, destination_file, or both");
            }

            var cached = downloadCache().download(dl.getUrl(), dl.getSha256());
            var machineType = container.machineType();

            if (hasDestinationFile) {
                copyToDestination(dl, cached, container, machineType);
            }

            if (!hasExtract) {
                return;
            }

            if (machineType == MachineType.VM) {
                // VMs use the incus-agent for file I/O (over vsock), which
                // cannot handle pushing large files. Mount the host directory
                // as a disk device and copy locally inside the VM instead.
                extractOnHostAndMountCopy(dl, cached, container);
            } else if (dl.isExtractInContainer()) {
                extractInContainer(dl, cached, container);
            } else {
                extractOnHostAndPush(dl, cached, container);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to process download for " + def.getName()
                    + ": " + e.getMessage(), e);
        }
    }

    private void copyToDestination(ToolDef.DownloadEntry dl, Path cached, Container container,
                                   MachineType machineType) throws IOException {
        var destination = expandUserHome(dl.getDestinationFile());
        var parent = Path.of(destination).getParent();

        if (readFromMount(cached, container, machineType, "Failed to copy download for " + def.getName(),
                mounted -> String.join("\n",
                        "set -e",
                        parent == null ? "" : "mkdir -p -- " + Container.shellQuote(parent.toString()),
                        "cp -- " + mounted + " " + Container.shellQuote(destination),
                        "chmod -- a+r " + Container.shellQuote(destination)))) {
            return;
        }
        // A push needs the directory first, so the steps around it are two checked execs
        if (parent != null) {
            container.exec("mkdir", "-p", "--", parent.toString())
                    .assertSuccess("Failed to create " + parent + " for " + def.getName());
        }
        container.filePush(cached.toString(), destination);
        container.exec("chmod", "--", "a+r", destination)
                .assertSuccess("Failed to make " + destination + " readable for " + def.getName());
    }

    /**
     * A download of at least this many bytes reaches a container through a read-only mount of the
     * cached file, which copies nothing; a smaller one is pushed, since the mount costs two device
     * writes and two execs that a push does not. A VM takes the mount at any size. Measured in
     * docs/dev/PERFORMANCE-NOTES.md "A large tool download read from a mount (issue #3230)".
     */
    static final long MOUNT_MIN_BYTES = 64L << 20;

    private static final String FILE_MOUNT = "/mnt/isx-download-file";

    /** Why a container cannot be given the cached file as a mount; the build pushes the file instead. */
    private static final class MountUnavailable extends Exception {
        MountUnavailable(String why) {
            super(why);
        }
    }

    /**
     * Runs {@code script} in the guest with the cached file mounted read-only, given its quoted
     * path there, and answers whether it did: false means the caller pushes the file instead. A VM
     * always takes the mount, and a failure to make it fails the build, since a push through the
     * agent is no route for a large file. A container takes it for a file of at least
     * {@link #MOUNT_MIN_BYTES}, and falls back to the push, with a note, when the mount cannot be
     * made. The script failing fails the build either way.
     *
     * <p>The file is staged beside the cache as a hard link ({@link #linkOrCopy}), so the guest sees
     * a directory holding that one file and nothing else of the cache.
     */
    private boolean readFromMount(Path cached, Container container, MachineType machineType, String failure,
                                  java.util.function.UnaryOperator<String> script) throws IOException {
        var vm = machineType == MachineType.VM;
        if (!vm && Files.size(cached) < MOUNT_MIN_BYTES) return false;
        var absoluteCached = cached.toAbsolutePath();
        var stagingDir = DownloadCache.stagingDirectory(absoluteCached, "mount");
        var staged = stagingDir.resolve(absoluteCached.getFileName());
        var deviceName = DeviceNames.hotplug("dl-file-" + def.getName());
        var mounted = FILE_MOUNT + "/" + staged.getFileName();
        try {
            linkOrCopy(absoluteCached, staged);
            ensureWorldReadable(stagingDir);
            if (vm) {
                container.exec("rm", "-rf", FILE_MOUNT);
                container.addDiskDevice(deviceName, HostResourceSetup.translateForVm(stagingDir.toString()), FILE_MOUNT, true);
                container.waitForPath(FILE_MOUNT);
            } else {
                try {
                    mountInContainer(container, deviceName, stagingDir, mounted);
                } catch (MountUnavailable e) {
                    BuildOutput.note("Pushing " + absoluteCached.getFileName() + " into the instance: " + e.getMessage());
                    return false;
                }
            }
            container.runQuiet(failure, "sh", "-c", script.apply(Container.shellQuote(mounted)));
            return true;
        } finally {
            removeMount(container, deviceName, FILE_MOUNT);
            FileTrees.deleteQuietlyGivingOwnerWrite(stagingDir);
        }
    }

    /**
     * Mounts {@code stagingDir} read-only in a running container and checks that {@code mounted},
     * the staged file's path there, can be read. Incus mounts a container's disk before the device
     * write answers, so one check is enough, and it names the file, never the mount point, which a
     * directory left by an earlier download would satisfy.
     */
    private static void mountInContainer(Container container, String deviceName, Path stagingDir, String mounted)
            throws MountUnavailable {
        var source = HostResourceSetup.translateForVm(stagingDir.toString());
        // On a Mac the appliance sees the home alone, at another path: an unchanged one is outside it
        if (Platform.isMacOS() && source.equals(stagingDir.toString())) {
            throw new MountUnavailable("the download cache is outside the home folder, which is all the VM can read");
        }
        try {
            container.addDiskDevice(deviceName, source, FILE_MOUNT, true);
        } catch (RuntimeException e) {
            throw new MountUnavailable("it could not be mounted read-only (" + e.getMessage() + ")");
        }
        if (!container.exec("test", "-r", mounted).success()) {
            throw new MountUnavailable("its read-only mount cannot be read in the instance");
        }
    }

    /**
     * Puts {@code cached} at {@code staged}, on the same filesystem: a hard link when the cached
     * file's mode already gives everyone read and execute either to all or to none, so that the
     * staging directory's {@code chmod -R a+rX} leaves the cached file's mode as it was; a copy
     * otherwise, when another user owns the cached file, and wherever a link cannot be made. The
     * mount is read-only, so the guest cannot write to the cached file through the link.
     */
    static void linkOrCopy(Path cached, Path staged) throws IOException {
        // A file another user owns would be linked, then fail the staging's chmod
        if (chmodLeavesAlone(cached) && ownedLikeStaging(cached, staged.getParent())) {
            try {
                Files.createLink(staged, cached);
                return;
            } catch (IOException | UnsupportedOperationException e) {
                // Copied below
            }
        }
        Files.copy(cached, staged);
    }

    /** Whether {@code file} has the owner of {@code stagingDir}, which this process made. */
    private static boolean ownedLikeStaging(Path file, Path stagingDir) {
        try {
            return Files.getOwner(file).equals(Files.getOwner(stagingDir));
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    /** Whether {@code chmod a+rX} would leave {@code file}'s mode as it is. */
    private static boolean chmodLeavesAlone(Path file) {
        try {
            var mode = Files.getPosixFilePermissions(file);
            var readable = mode.containsAll(EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ));
            var execute = EnumSet.of(PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_EXECUTE);
            execute.retainAll(mode);
            return readable && (execute.isEmpty() || execute.size() == 3);
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    /**
     * Detach a download's mount and remove its mount point. An interrupted wait for the mount
     * throws with the interrupt flag set, and an Incus request on that thread would fail at once,
     * leaving the device attached; so the flag is held aside here and set again afterwards.
     */
    private static void removeMount(Container container, String deviceName, String mountPath) {
        var interrupted = Thread.interrupted();
        try {
            try { container.removeDiskDevice(deviceName); } catch (Exception ignored) {}
            try { container.exec("rm", "-rf", mountPath); } catch (Exception ignored) {}
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String expandUserHome(String path) {
        if ("~".equals(path)) {
            return "/home/agentuser";
        }
        if (path.startsWith("~/")) {
            return "/home/agentuser/" + path.substring(2);
        }
        return path;
    }

    private void extractInContainer(ToolDef.DownloadEntry dl, Path cached, Container container) throws IOException {
        var filename = cached.getFileName().toString();
        var containerArchive = "/tmp/" + filename;

        // A large archive is read where it is, so the guest never holds a copy of it
        if (readFromMount(cached, container, MachineType.CONTAINER, "Failed to extract " + filename + " in container",
                mounted -> String.join("\n",
                        "set -e",
                        "mkdir -p -- " + Container.shellQuote(dl.getExtract()),
                        "tar xf " + mounted + " -C " + Container.shellQuote(dl.getExtract()),
                        readableOutsideMounts(dl.getExtract()),
                        linksScript(dl)))) {
            return;
        }
        container.filePush(cached.toString(), containerArchive);
        // One exec, checked: the archive goes whether or not tar succeeded
        container.runQuiet("Failed to extract " + filename + " in container", "sh", "-c", String.join("\n",
                "set -e",
                // The action is parsed again when the trap fires, so the path is quoted twice
                "trap " + Container.shellQuote("rm -f -- " + Container.shellQuote(containerArchive)) + " EXIT",
                "mkdir -p -- " + Container.shellQuote(dl.getExtract()),
                "tar xf " + Container.shellQuote(containerArchive) + " -C " + Container.shellQuote(dl.getExtract()),
                readableOutsideMounts(dl.getExtract()),
                linksScript(dl)));
    }

    /**
     * A shell command that makes {@code path} and everything below it readable, except the mount
     * points below it and what they hold: a read-only host resource under the extraction directory
     * (one at {@code /opt/x} beside an archive extracted into {@code /opt}) makes {@code chmod -R}
     * fail. Only then is the tree walked again around the mounts, as {@link Container#chown} does;
     * symlinks are left alone, never their targets. A failure anywhere else fails the command.
     */
    static String readableOutsideMounts(String path) {
        var p = Container.shellQuote(path);
        return "chmod -R -- a+rX " + p + " 2>/dev/null || { chmod -- a+rX " + p + " && find " + p
                + " -mindepth 1 -exec mountpoint -q {} \\; -prune -o ! -type l -exec chmod -- a+rX {} +; }";
    }

    /** The {@code ln -sf} of each of the download's links, one line each; empty when it has none. */
    private static String linksScript(ToolDef.DownloadEntry dl) {
        var script = new StringBuilder();
        for (var link : dl.getLinks().entrySet()) {
            script.append("ln -sf -- ").append(Container.shellQuote(link.getKey())).append(' ')
                    .append(Container.shellQuote(link.getValue())).append('\n');
        }
        return script.toString();
    }

    /** Makes the download's links in one checked exec, when it has any. */
    private void makeLinks(ToolDef.DownloadEntry dl, Container container) {
        if (dl.getLinks().isEmpty()) return;
        container.runQuiet("Failed to link the files of " + def.getName(), "sh", "-c", "set -e\n" + linksScript(dl));
    }

    private void extractOnHostAndMountCopy(ToolDef.DownloadEntry dl, Path cached, Container container)
            throws IOException {
        var extractDir = DownloadCache.stagingDirectory(cached, "extract");
        var deviceName = DeviceNames.hotplug("dl-" + def.getName());
        var mountPath = "/mnt/isx-download";
        try {
            extractOnHost(cached, extractDir);
            ensureWorldReadable(extractDir);

            // Remove stale mount point from a previous tool's download so
            // waitForPath detects the new virtio-fs mount, not the leftover dir
            container.exec("rm", "-rf", mountPath);
            container.addDiskDevice(deviceName, HostResourceSetup.translateForVm(extractDir.toString()), mountPath, true);
            container.waitForPath(mountPath);
            container.runQuiet("Failed to copy download for " + def.getName(), "sh", "-c", String.join("\n",
                    "set -e",
                    "mkdir -p -- " + Container.shellQuote(dl.getExtract()),
                    "cp -a " + Container.shellQuote(mountPath + "/.") + " " + Container.shellQuote(dl.getExtract()),
                    readableOutsideMounts(dl.getExtract()),
                    linksScript(dl)));
        } finally {
            removeMount(container, deviceName, mountPath);
            FileTrees.deleteQuietlyGivingOwnerWrite(extractDir);
        }
    }

    private void extractOnHostAndPush(ToolDef.DownloadEntry dl, Path cached, Container container)
            throws IOException {
        var extractDir = DownloadCache.stagingDirectory(cached, "extract");
        try {
            extractOnHost(cached, extractDir);
            ensureWorldReadable(extractDir);

            container.exec("mkdir", "-p", "--", dl.getExtract())
                    .assertSuccess("Failed to create " + dl.getExtract() + " for " + def.getName());
            try (var entries = Files.list(extractDir)) {
                for (var entry : entries.toList()) {
                    container.filePushRecursive(entry.toString(), dl.getExtract());
                }
            }
            makeLinks(dl, container);
        } finally {
            FileTrees.deleteQuietlyGivingOwnerWrite(extractDir);
        }
    }

    private static void extractOnHost(Path archive, Path destDir) throws IOException {
        var name = archive.getFileName().toString().toLowerCase();
        var archivePath = archive.toString();
        var destPath = destDir.toString();
        if (name.endsWith(".tar.gz") || name.endsWith(".tgz")) {
            runProcess("Extraction of " + archive, "tar", "xzf", archivePath, "-C", destPath);
        } else if (name.endsWith(".tar.bz2")) {
            runProcess("Extraction of " + archive, "tar", "xjf", archivePath, "-C", destPath);
        } else if (name.endsWith(".tar.xz")) {
            runProcess("Extraction of " + archive, "tar", "xJf", archivePath, "-C", destPath);
        } else if (name.endsWith(".zip")) {
            runProcess("Extraction of " + archive, "unzip", "-q", archivePath, "-d", destPath);
        } else {
            throw new IOException("Unsupported archive format: " + name);
        }
    }

    /**
     * Chown file and any root-owned parent directories inside /home that
     * writeFile's mkdir -p created. Without this, a tool writing
     * /home/user/.config/foo.conf leaves .config owned by root, blocking
     * later run_as_user steps from creating siblings.
     */
    private static void chownWithParents(Container container, String path, String owner) {
        container.chown(path, owner);
        var ownerUser = owner.split(":")[0];
        var home = "/home/" + ownerUser;
        container.sh(
                "d=$(dirname " + Container.shellQuote(path) + "); " +
                "while [ \"$d\" != " + Container.shellQuote(home) + " ] && " +
                      "[ \"$d\" != / ] && " +
                      "case $d in " + Container.shellQuote(home) + "/*) true;; *) false;; esac; do " +
                "  [ \"$(stat -c %U \"$d\")\" = root ] && chown " + Container.shellQuote(owner) + " \"$d\"; " +
                "  d=$(dirname \"$d\"); " +
                "done");
    }

    private static void ensureWorldReadable(Path dir) throws IOException {
        runProcess("chmod " + dir, "chmod", "-R", "a+rX", dir.toString());
    }

    /** Runs a host command for tool setup and returns what it printed. */
    static String runProcess(String label, String... command) throws IOException {
        // Captured, not inherited: this runs under a live step line, which the child's own
        // terminal output would be drawn over. In a session of its own: a build's first Ctrl+C
        // may be a copy, and only isx may take it (#1425); an interrupt stops its whole tree.
        var outcome = Subprocess.command(List.of(command))
                .unbounded("extracts or changes a local file tree, which ends by itself; a limit would refuse a large tool")
                .noInput()
                .merged(OUTPUT_LIMIT)
                .ownSession()
                .run();
        return switch (outcome) {
            case Subprocess.Outcome.Exited e when e.code() == 0 -> e.out().stdout().strip();
            case Subprocess.Outcome.Exited e -> {
                var output = e.out().stdout().strip();
                throw new IOException(label + " failed (exit code " + e.code() + ")" + (output.isEmpty() ? "" : ": " + output));
            }
            case Subprocess.Outcome.FailedToStart f -> throw new IOException(label + " could not start: " + f.cause().getMessage(), f.cause());
            case Subprocess.Outcome.Interrupted i -> throw new IOException(label + " interrupted");
            // Neither can happen without a limit or a cancel source
            case Subprocess.Outcome.TimedOut t -> throw new IOException(label + " timed out");
            case Subprocess.Outcome.Cancelled c -> throw new IOException(label + " cancelled");
        };
    }

    /** The most of a setup command's output kept, its end: it is shown only when the command fails. */
    private static final int OUTPUT_LIMIT = 64 * 1024;
}
