package dev.incusspawn.tool;

import dev.incusspawn.util.HostFile;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

import dev.incusspawn.FileTrees;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.DerivedName;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.vm.VmManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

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

    /**
     * Derived: it declares servers, and nothing that usually puts a command on the PATH (a
     * package, a root {@code run} step, a file, a download linked or placed outside {@code /opt},
     * a {@code PATH} entry in {@code env}).
     * {@code run_as_user} does not count, since a server's own preparation runs there.
     */
    @Override
    public boolean onlyMcpServers() {
        return !def.getMcp().isEmpty() && def.getPackages().isEmpty() && def.getRun().isEmpty()
                && def.getFiles().isEmpty()
                && def.getEnv().stream().noneMatch(e -> "PATH".equals(e.getName()))
                && def.getDownloads().stream().allMatch(d -> d.getLinks().isEmpty()
                        && underOpt(d.getExtract()) && underOpt(d.getDestinationFile()));
    }

    private static boolean underOpt(String path) {
        return path == null || path.startsWith("/opt/");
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
    public java.util.List<String> conflicts() {
        return def.getConflicts();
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
                dev.incusspawn.Warnings.warn(format("The tool %s declares %s as a credential placeholder but does not export it,"
                        + " so the proxy does not add that credential.", line(name()), line(placeholder.env())));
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
        install(container, resolvedParams, java.util.Map.of(), ToolSetup.outsideBuild(container));
    }

    @Override
    public void install(Container container, java.util.Map<String, String> resolvedParams,
                        java.util.Map<String, String> accountSelection, Output.Group tools) {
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
            tools.stepProgress(format("downloading %s", line(fileName(dl.getUrl()))));
            processDownload(dl, container);
        }

        // 2. Shell commands as root, then 3. as agentuser (with parameter substitution)
        runScripts(container, "", def.getRun(), def.getRunAsUser(), resolvedParams, tools);

        // 4. Files (with parameter substitution in path and content), each replaced or, with
        // merge: json, deep-merged into the JSON already there, then given its owner and mode
        for (var file : def.getFiles()) {
            var path = ParameterSubstitutor.substitute(file.getPath(), resolvedParams);
            var content = ParameterSubstitutor.substitute(file.getContent(), resolvedParams);
            if (file.mergesJson()) {
                tools.stepProgress(format("merging into %s", line(path)));
                content = JsonFileMerge.contentFor(container, def.getName(), path, content);
            } else {
                tools.stepProgress(format("writing %s", line(path)));
            }
            writeFileWithPermissions(container, path, content, file.getOwner(), file.getMode());
        }

        // 5. Environment variables are collected centrally by BuildCommand
        // and written to /etc/profile.d/isx-env.sh — see envEntries().

        // 6. Verification runs later, from ToolVerifier: a verify often needs another tool's
        // environment (Maven needs the JDK's JAVA_HOME), which exists only once every tool is
        // installed and isx-env.sh is written.
    }

    /**
     * A {@code reconfigure:} section's steps alone, when the definition has one: a child template's
     * change of a reconfigurable parameter then fetches, extracts and writes nothing else (#2829).
     * Without one, the whole install runs again.
     */
    @Override
    public void reconfigure(Container container, java.util.Map<String, String> resolvedParams) {
        reconfigure(container, resolvedParams, java.util.Map.of(), ToolSetup.outsideBuild(container));
    }

    @Override
    public void reconfigure(Container container, java.util.Map<String, String> resolvedParams,
                            java.util.Map<String, String> accountSelection, Output.Group tools) {
        var steps = def.getReconfigure();
        if (steps == null) {
            install(container, resolvedParams, accountSelection, tools);
            return;
        }
        runScripts(container, "reconfigure.", steps.getRun(), steps.getRunAsUser(), resolvedParams, tools);
    }

    /** {@code run} as root, then {@code runAsUser} as agentuser, each substituted; {@code section} prefixes their keys in the build log. */
    private void runScripts(Container container, String section, java.util.List<String> run,
                            java.util.List<String> runAsUser, java.util.Map<String, String> resolvedParams,
                            Output.Group tools) {
        for (var script : run) {
            var substituted = ParameterSubstitutor.substitute(script, resolvedParams);
            tools.stepProgress(line(firstLine(substituted)));
            container.runDeclared("tool '" + def.getName() + "' " + section + "run", substituted,
                    "Failed to run setup for " + def.getName());
        }
        for (var script : runAsUser) {
            var substituted = ParameterSubstitutor.substitute(script, resolvedParams);
            tools.stepProgress(line(firstLine(substituted)));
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

    /** What the progress line shows of {@code script}: its first line that does more than set shell options. */
    private static String firstLine(String script) {
        if (script == null) return "";
        var line = script.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("set -")).findFirst().orElse("");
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

        if (machineType == MachineType.VM) {
            copyFileViaMount(def.getName(), cached, destination, parent, container);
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

    static void copyFileViaMount(String toolName, Path cached, String destination, Path parent, Container container)
            throws IOException {
        var absoluteCached = cached.toAbsolutePath();
        var stagingDir = DownloadCache.stagingDirectory(absoluteCached, "mount");
        var staged = stagingDir.resolve(absoluteCached.getFileName());
        var deviceName = DerivedName.HOTPLUG_DEVICE.of("dl-file-" + toolName);
        var mountPath = "/mnt/isx-download-file";
        try {
            linkOrCopy(absoluteCached, staged);
            ensureWorldReadable(stagingDir);
            container.exec("rm", "-rf", mountPath);
            container.addDiskDevice(deviceName, HostResourceSetup.translateForVm(stagingDir.toString()), mountPath, true);
            container.waitForPath(mountPath);
            container.runQuiet("Failed to copy download for " + toolName, "sh", "-c", String.join("\n",
                    "set -e",
                    parent == null ? "" : "mkdir -p -- " + Container.shellQuote(parent.toString()),
                    "cp -- " + Container.shellQuote(mountPath + "/" + staged.getFileName()) + " " + Container.shellQuote(destination),
                    "chmod -- a+r " + Container.shellQuote(destination)));
        } finally {
            removeMount(container, deviceName, mountPath);
            HostFile.delete(stagingDir).madeHere().treeQuietlyGivingOwnerWrite();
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

    /** Detach a download's mount and remove its mount point, also after an interrupted wait for the mount. */
    private static void removeMount(Container container, String deviceName, String mountPath) {
        withoutInterrupt(() -> {
            // A VM's virtiofs mount is owned by incus-agent and goes away asynchronously after
            // deviceRemove; unmount it in the guest first so rm -rf and the next download never
            // hit a busy or stale mount point.
            var quoted = Container.shellQuote(mountPath);
            try { container.sh("mountpoint -q " + quoted + " && umount " + quoted + "; true"); } catch (Exception ignored) {}
            try { container.removeDiskDevice(deviceName); } catch (Exception ignored) {}
            try { container.exec("rm", "-rf", mountPath); } catch (Exception ignored) {}
        });
    }

    /**
     * Runs {@code cleanup} with the thread's interrupt flag held aside, and sets it again afterwards.
     * On an interrupted thread an Incus request fails at once and a host command is stopped as it
     * starts, so the cleanup would leave behind what it is there to remove.
     */
    private static void withoutInterrupt(Runnable cleanup) {
        var interrupted = Thread.interrupted();
        try {
            cleanup.run();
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

    private void extractInContainer(ToolDef.DownloadEntry dl, Path cached, Container container) {
        var filename = cached.getFileName().toString();
        var containerArchive = "/tmp/" + filename;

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
        var deviceName = DerivedName.HOTPLUG_DEVICE.of("dl-dir-" + def.getName());
        var mountPath = "/mnt/isx-download";
        try {
            extractOnHost(cached, extractDir);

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
            HostFile.delete(extractDir).madeHere().treeQuietlyGivingOwnerWrite();
        }
    }

    private void extractOnHostAndPush(ToolDef.DownloadEntry dl, Path cached, Container container)
            throws IOException {
        var extractDir = DownloadCache.stagingDirectory(cached, "extract");
        try {
            extractOnHost(cached, extractDir);

            container.exec("mkdir", "-p", "--", dl.getExtract())
                    .assertSuccess("Failed to create " + dl.getExtract() + " for " + def.getName());
            try (var entries = Files.list(extractDir)) {
                for (var entry : entries.toList()) {
                    container.filePushRecursive(entry.toString(), dl.getExtract());
                }
            }
            makeLinks(dl, container);
        } finally {
            HostFile.delete(extractDir).madeHere().treeQuietlyGivingOwnerWrite();
        }
    }

    /** The most files, directories and links isx unpacks from one archive on the host. */
    static final int MAX_EXTRACTED_ENTRIES = 100_000;
    /** The most bytes isx unpacks from one archive on the host. */
    static final long MAX_EXTRACTED_BYTES = 8L << 30;
    /** The pause between two counts of what an extraction has written so far. */
    private static final Duration EXTRACTION_CHECK = Duration.ofMillis(250);

    private static void extractOnHost(Path archive, Path destDir) throws IOException {
        extractOnHost(archive, destDir, MAX_EXTRACTED_ENTRIES, MAX_EXTRACTED_BYTES);
    }

    /**
     * Unpacks {@code archive} into {@code destDir}, an empty directory of isx's own, and makes the
     * result readable by everyone. The host's {@code tar} and {@code unzip} refuse what would be
     * written outside {@code destDir}; isx adds the limits and the refusal of FIFOs and the like, both
     * read from the files written, never from the archive's headers (design/templates.md "A tool
     * archive is unpacked on the host within limits").
     */
    static void extractOnHost(Path archive, Path destDir, int maxEntries, long maxBytes) throws IOException {
        var name = archive.getFileName().toString().toLowerCase();
        var archivePath = archive.toString();
        var destPath = destDir.toString();
        List<String> command;
        if (name.endsWith(".tar.gz") || name.endsWith(".tgz")) {
            command = untar("-xzf", archivePath, destPath);
        } else if (name.endsWith(".tar.bz2")) {
            command = untar("-xjf", archivePath, destPath);
        } else if (name.endsWith(".tar.xz")) {
            command = untar("-xJf", archivePath, destPath);
        } else if (name.endsWith(".zip")) {
            command = List.of("unzip", "-q", archivePath, "-d", destPath);
        } else {
            throw new IOException("Unsupported archive format: " + name);
        }
        try {
            extractWithin(new ExtractedSize(maxEntries, maxBytes), command, archive, destDir);
        } catch (IOException e) {
            // tar can write paths too long for Java to delete, which would stay on the host's disk; chmod and rm can
            withoutInterrupt(() -> {
                hostProcess(List.of("chmod", "-R", "u+rwX", destPath)).run();
                hostProcess(List.of("rm", "-rf", destPath)).run();
            });
            throw e;
        }
    }

    private static void extractWithin(ExtractedSize size, List<String> command, Path archive, Path destDir)
            throws IOException {
        var outcome = hostProcess(command).watch(EXTRACTION_CHECK, process -> size.count(destDir)).run();
        if (size.exceeded == null && size.uncounted == null) {
            output("Extraction of " + archive, outcome);
            // First, so that the last count can read every directory
            ensureWorldReadable(destDir);
            size.count(destDir);
        }
        if (size.exceeded != null) {
            throw new IOException(archive.getFileName() + " unpacks to more than " + size.exceeded
                    + ", the most isx unpacks on the host; download and unpack it in one of the tool's `run:` steps instead");
        }
        if (size.uncounted != null) {
            throw new IOException(archive.getFileName() + " unpacks to files isx cannot count: " + size.uncounted);
        }
        if (size.special != null) {
            throw new IOException(archive.getFileName() + " holds " + destDir.relativize(size.special)
                    + ", which is neither a file, a directory nor a symlink");
        }
    }

    /** Root's {@code tar} would otherwise give the files the archive's owners and setuid bits. */
    private static List<String> untar(String flags, String archive, String destDir) {
        return List.of("tar", "--no-same-owner", "--no-same-permissions", flags, archive, "-C", destDir);
    }

    /** Counts what an extraction has written, up to its limits; never follows a symlink. */
    private static final class ExtractedSize extends SimpleFileVisitor<Path> {
        private final int maxEntries;
        private final long maxBytes;
        private int entries;
        private long bytes;
        /** The limit that was passed, as the error names it, or null. */
        String exceeded;
        /** An entry that is no file, directory or symlink, or null. */
        Path special;
        /** Why an entry could not be counted, or null: it may be of any size, so the archive is refused. */
        String uncounted;

        ExtractedSize(int maxEntries, long maxBytes) {
            this.maxEntries = maxEntries;
            this.maxBytes = maxBytes;
        }

        /** Counts the tree at {@code root} afresh and says whether it is within the limits. */
        boolean count(Path root) {
            entries = -1; // the root itself
            bytes = 0;
            special = null;
            uncounted = null;
            try {
                Files.walkFileTree(root, this);
            } catch (IOException e) {
                // The visitor throws nothing and handles each entry's own failure
                throw new UncheckedIOException(e);
            }
            return exceeded == null && uncounted == null;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            // Listed but not searchable: what is in it could not be measured
            if (!Files.isExecutable(dir)) FileTrees.giveOwnerAccess(dir);
            return add(0);
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            if (attrs.isOther()) special = file;
            // A sparse file and each name of a hard link count whole, as the push into the instance sends them
            return add(attrs.isRegularFile() ? attrs.size() : 0);
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
            // Gone since it was listed: tar replaces the placeholders it makes for some links
            if (failure instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
            // An archive can close a directory to its owner, which must not hide what is in it
            if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) && FileTrees.giveOwnerAccess(file)) {
                Files.walkFileTree(file, this);
                return next();
            }
            // Closed by tar while it was read: the next count opens it, and the last one comes after the chmod
            if (failure instanceof AccessDeniedException) return FileVisitResult.CONTINUE;
            return cannotCount(failure);
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException failure) {
            return failure == null ? FileVisitResult.CONTINUE : cannotCount(failure);
        }

        /** Such as a path longer than the system takes, which {@code tar} can write relative to its directory. */
        private FileVisitResult cannotCount(IOException failure) {
            uncounted = failure instanceof FileSystemException f && f.getReason() != null
                    ? f.getReason() : failure.getClass().getSimpleName();
            return FileVisitResult.TERMINATE;
        }

        private FileVisitResult next() {
            return exceeded == null && uncounted == null ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
        }

        private FileVisitResult add(long size) {
            bytes += size;
            if (++entries > maxEntries) exceeded = String.format(Locale.ROOT, "%,d files, directories and links", maxEntries);
            else if (bytes > maxBytes) exceeded = VmManager.humanDiskSize(maxBytes);
            return next();
        }
    }

    /**
     * Write {@code content} to {@code path}, then apply optional {@code owner} (including any
     * root-owned parent directories inside /home that mkdir -p created) and {@code mode} in a
     * single guest exec. Without parent-directory chown, a tool writing /home/user/.config/foo.conf
     * leaves .config owned by root, blocking later run_as_user steps from creating siblings.
     */
    private static void writeFileWithPermissions(Container container, String path, String content,
                                                 String owner, String mode) {
        var script = new StringBuilder();
        script.append("set -e\n");
        script.append(Container.writeFileScript(path, content)).append('\n');
        if (owner != null && !owner.isEmpty()) {
            script.append(Container.chownScript(path, owner)).append('\n');
            var qPath = Container.shellQuote(path);
            var qOwner = Container.shellQuote(owner);
            var ownerUser = owner.split(":")[0];
            var qHome = Container.shellQuote("/home/" + ownerUser);
            script.append("d=$(dirname ").append(qPath).append("); ")
                    .append("while [ \"$d\" != ").append(qHome).append(" ] && ")
                    .append("[ \"$d\" != / ] && ")
                    .append("case $d in ").append(qHome).append("/*) true;; *) false;; esac; do ")
                    .append("[ \"$(stat -c %U \"$d\")\" = root ] && chown ").append(qOwner).append(" \"$d\" || true; ")
                    .append("d=$(dirname \"$d\"); done\n");
        }
        if (mode != null) {
            script.append("chmod -- ").append(Container.shellQuote(mode)).append(' ')
                    .append(Container.shellQuote(path)).append('\n');
        }
        container.sh(script.toString()).assertSuccess("Failed to write " + path);
    }

    private static void ensureWorldReadable(Path dir) throws IOException {
        runProcess("chmod " + dir, "chmod", "-R", "a+rX", dir.toString());
    }

    /** Runs a host command for tool setup and returns what it printed. */
    static String runProcess(String label, String... command) throws IOException {
        return output(label, hostProcess(List.of(command)).run());
    }

    private static Subprocess.Ready hostProcess(List<String> command) {
        // Captured, not inherited: this runs under a live step line, which the child's own
        // terminal output would be drawn over. In a session of its own: a build's first Ctrl+C
        // may be a copy, and only isx may take it (#1425); an interrupt stops its whole tree.
        return Subprocess.command(command)
                .unbounded("extracts or changes a local file tree, which ends by itself; a limit would refuse a large tool")
                .noInput()
                .merged(OUTPUT_LIMIT)
                .ownSession();
    }

    /** What the process printed, or why it failed as an exception. */
    private static String output(String label, Subprocess.Outcome outcome) throws IOException {
        return switch (outcome) {
            case Subprocess.Outcome.Exited e when e.code() == 0 -> e.out().stdout().forParsing().strip();
            case Subprocess.Outcome.Exited e -> {
                var output = e.out().stdout().toString();
                throw new IOException(label + " failed (exit code " + e.code() + ")" + (output.isEmpty() ? "" : ": " + output));
            }
            case Subprocess.Outcome.FailedToStart f -> throw new IOException(label + " could not start: " + f.cause().getMessage(), f.cause());
            case Subprocess.Outcome.Interrupted i -> throw new IOException(label + " interrupted");
            // Neither can happen: there is no limit, and an extraction its watch stopped is reported by its caller
            case Subprocess.Outcome.TimedOut t -> throw new IOException(label + " timed out");
            case Subprocess.Outcome.Cancelled c -> throw new IOException(label + " cancelled");
        };
    }

    /** The most of a setup command's output kept, its end: it is shown only when the command fails. */
    private static final int OUTPUT_LIMIT = 64 * 1024;
}
