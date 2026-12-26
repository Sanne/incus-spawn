package dev.incusspawn.tool;

import dev.incusspawn.Platform;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.SessionProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class YamlToolSetupTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");
    private static final String CONTAINER = "test-container";

    private static IncusClient mockIncusWithArch() {
        var incus = mock(IncusClient.class);
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.CONTAINER);
        return incus;
    }

    @Test
    void declaresPackages() {
        var def = new ToolDef();
        def.setName("test");
        def.setPackages(List.of("pkg-a", "pkg-b"));

        var setup = new YamlToolSetup(def);
        assertEquals(List.of("pkg-a", "pkg-b"), setup.packages());
    }

    @Test
    void actionsAreTheDeclaredOnes() throws IOException {
        var def = ToolDef.loadFromStream(new ByteArrayInputStream("""
                name: test
                actions:
                  - label: Open
                    type: url
                """.getBytes()));
        assertEquals(List.of("Open"), new YamlToolSetup(def).actions().stream().map(ToolDef.ActionEntry::getLabel).toList());
    }

    @Test
    void emptyActionsKeyMeansNoActions() throws IOException {
        var def = ToolDef.loadFromStream(new ByteArrayInputStream("""
                name: test
                actions:
                """.getBytes()));
        assertEquals(List.of(), new YamlToolSetup(def).actions());
    }

    @Test
    void executesAllStepsInOrder() {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(OK);

        var def = new ToolDef();
        def.setName("full-tool");
        def.setDescription("Full test");
        def.setPackages(List.of("pkg-a", "pkg-b"));
        def.setRun(List.of("echo root-step"));
        def.setRunAsUser(List.of("echo user-step"));
        var file = new ToolDef.FileEntry();
        file.setPath("/etc/test.conf");
        file.setContent("content");
        file.setOwner("testuser:testuser");
        def.setFiles(List.of(file));
        def.setEnv(List.of(EnvEntry.set("X", "1")));
        def.setVerify("test-tool --version");

        var setup = new YamlToolSetup(def);
        setup.install(Container.forBuildSteps(incus, CONTAINER), java.util.Map.of());

        InOrder order = inOrder(incus);

        // Packages are installed in bulk by BuildCommand, not by install().

        // 1. run -> runDeclared -> shellExec with sh -c
        order.verify(incus).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), eq("echo root-step"));

        // 2. run_as_user -> runDeclaredAsUser -> execInContainer (su - user -c)
        order.verify(incus).execInContainer(eq(CONTAINER),
                eq("agentuser"), eq("echo user-step"));

        // 3. writeFile -> shellExec with sh -c (heredoc)
        order.verify(incus).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), contains("/etc/test.conf"));

        // 4. chown -> shellExec
        order.verify(incus).shellExec(eq(CONTAINER),
                eq("chown"), eq("-R"), eq("testuser:testuser"), eq("/etc/test.conf"));

        // 5. env is no longer written by install() — collected centrally by BuildCommand

        // 6. verify is not run by install() -- ToolVerifier runs it once isx-env.sh exists
        verify(incus, never()).shellExec(eq(CONTAINER), eq("test-tool"), eq("--version"));
        verify(incus, never()).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), contains("test-tool"));
    }

    @Test
    void runStepsAreRecordedInTheBuildsCommandLogAndNothingElseIs() {
        // #1742: a tool's run and run_as_user steps, as substituted, with what they printed;
        // the file it writes is isx's own command, not one the definition wrote
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.shellExec(CONTAINER, "sh", "-c", "echo root 21")).thenReturn(new IncusClient.ExecResult(0, "root 21\n", ""));
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(new IncusClient.ExecResult(0, "", "user\n"));
        var def = new ToolDef();
        def.setName("jdk");
        def.setRun(List.of("echo root ${param_version}"));
        def.setRunAsUser(List.of("echo user"));
        var file = new ToolDef.FileEntry();
        file.setPath("/etc/jdk.conf");
        file.setContent("content");
        def.setFiles(List.of(file));
        var recorded = new java.util.ArrayList<String>();
        var container = Container.forBuildSteps(incus, CONTAINER, dev.incusspawn.util.RecordingOutput.QUIET,
                (step, command, result, took) -> recorded.add(step + " | " + command + " | " + result.stdout().forParsing() + result.stderr().forParsing()));

        new YamlToolSetup(def).install(container, Map.of("version", "21"));

        assertEquals(List.of("tool 'jdk' run | echo root 21 | root 21\n", "tool 'jdk' run_as_user | echo user | user\n"), recorded);
    }

    @Test
    void verifyCommandSubstitutesParameters() {
        var def = new ToolDef();
        def.setName("jdk");
        def.setVerify("/opt/jdks/${param_jdk_id}/bin/java -version");
        assertEquals("/opt/jdks/labsjdk/bin/java -version",
                new YamlToolSetup(def).verifyCommand(Map.of("jdk_id", "labsjdk")));

        def.setVerify(null);
        assertNull(new YamlToolSetup(def).verifyCommand(Map.of()));
    }

    @Test
    void progressFileNameNeverRejectsAUrl() {
        assertEquals("apache-maven-3.10.1-bin.tar.gz", YamlToolSetup.fileName(
                "https://archive.apache.org/dist/maven/maven-3/3.10.1/binaries/apache-maven-3.10.1-bin.tar.gz"));
        assertEquals("tool.zip", YamlToolSetup.fileName("https://example.com/tool.zip?sig=a/b#frag"));
        // Malformed URLs are DownloadCache's to reject, with the tool named in the error.
        assertEquals("bad {name}.tgz", YamlToolSetup.fileName("https://example.com/bad {name}.tgz"));
        assertEquals("", YamlToolSetup.fileName(null));
    }

    private static ToolDef.DownloadEntry download(String arch) {
        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool-" + arch);
        dl.setDestinationFile("/usr/local/bin/tool");
        dl.setArch(arch);
        return dl;
    }

    /** The declared architectures win; without them, downloads all for others mean none here (#2357). */
    @Test
    void supportedArchitecturesAreTheDeclaredOnesElseThoseTheDownloadsCover() {
        var def = new ToolDef();
        def.setName("t");
        var setup = new YamlToolSetup(def);
        assertNull(setup.unsupportedOn("aarch64"), "no downloads, no declaration: every architecture");

        def.setDownloads(List.of(download("x86_64")));
        assertNull(setup.unsupportedOn("x86_64"));
        assertEquals("has downloads only for x86_64", setup.unsupportedOn("aarch64"));

        def.setDownloads(List.of(download("x86_64"), download(null)));
        assertNull(setup.unsupportedOn("aarch64"), "a download for every architecture");

        def.setDownloads(List.of(download("x86_64"), download("aarch64")));
        assertNull(setup.unsupportedOn("aarch64"));

        def.setArchitectures(List.of("x86_64"));
        assertEquals("supports only x86_64", setup.unsupportedOn("aarch64"));
        assertNull(setup.unsupportedOn("x86_64"));
    }

    /** Should a build reach it anyway, an unsupported tool installs nothing at all. */
    @Test
    void anUnsupportedToolInstallsNothing() {
        var incus = mockIncusWithArch();
        var def = new ToolDef();
        def.setName("arm-only");
        def.setArchitectures(List.of("aarch64"));
        def.setRun(List.of("echo hi"));

        var e = assertThrows(IllegalStateException.class,
                () -> new YamlToolSetup(def).install(Container.forBuildSteps(incus, CONTAINER), Map.of()));
        assertEquals("Tool 'arm-only' supports only aarch64, and this instance is x86_64", e.getMessage());
        verify(incus, only()).getInstanceArchitecture(CONTAINER);
    }

    @Test
    void minimalToolDoesNothing() {
        var incus = mockIncusWithArch();

        var def = new ToolDef();
        def.setName("empty");

        var setup = new YamlToolSetup(def);
        setup.install(Container.forBuildSteps(incus, CONTAINER), java.util.Map.of());

        // Only getArchitecture is called for an empty tool (to filter downloads)
        verify(incus, only()).getInstanceArchitecture(CONTAINER);
    }

    @Test
    void packagesOnlyToolHasNoInstallInteractions() {
        var incus = mockIncusWithArch();

        var def = new ToolDef();
        def.setName("pkg-only");
        def.setPackages(List.of("vim"));

        var setup = new YamlToolSetup(def);
        assertEquals(List.of("vim"), setup.packages());

        setup.install(Container.forBuildSteps(incus, CONTAINER), java.util.Map.of());

        // Packages are installed in bulk by BuildCommand — only getArchitecture is called
        verify(incus, only()).getInstanceArchitecture(CONTAINER);
    }

    @Test
    void downloadsExecuteBeforeRunCommands(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        // Create a fake archive (just a file to make the extraction step work)
        var fakeArchive = tempDir.resolve("tool.tar.gz");
        Files.writeString(fakeArchive, "fake");

        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(fakeArchive);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.tar.gz");
        dl.setSha256("abc123");
        dl.setExtract("/opt");
        dl.setLinks(Map.of("/opt/tool/bin/tool", "/usr/local/bin/tool"));

        var def = new ToolDef();
        def.setName("dl-tool");
        def.setDownloads(List.of(dl));
        def.setRun(List.of("echo after-download"));

        var setup = new YamlToolSetup(def, downloadCache);
        // install() will fail at the extractOnHost step since fakeArchive isn't a real archive,
        // but we can verify that downloadCache.download() was called before any run commands
        try {
            setup.install(Container.forBuildSteps(incus, CONTAINER), java.util.Map.of());
        } catch (RuntimeException expected) {
            // Extraction of the fake archive will fail
        }

        // Verify download was attempted (before the run commands)
        verify(downloadCache).download("https://example.com/tool.tar.gz", "abc123");
        // The run command should NOT have been called since downloads failed first
        verify(incus, never()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), eq("echo after-download"));
    }

    @Test
    void destinationFileCopiesDownloadWithoutExtracting(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var downloaded = tempDir.resolve("bash_completion.bash");
        Files.writeString(downloaded, "complete -W clean mvn");

        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/bash_completion.bash");
        dl.setSha256("abc123");
        dl.setDestinationFile("~/.bashrc.d/maven-bash-completion.sh");

        var def = new ToolDef();
        def.setName("maven-completion");
        def.setDownloads(List.of(dl));

        new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        var destination = "/home/agentuser/.bashrc.d/maven-bash-completion.sh";
        InOrder order = inOrder(incus);
        order.verify(incus).shellExec(CONTAINER, "mkdir", "-p", "--", "/home/agentuser/.bashrc.d");
        order.verify(incus).filePush(downloaded.toString(), CONTAINER, destination);
        order.verify(incus).shellExec(CONTAINER, "chmod", "--", "a+r", destination);
        verify(incus, never()).filePushRecursive(any(), any(), any());
    }

    /** A step around the push that fails fails the build, rather than leaving the file unreadable. */
    @Test
    void destinationFileFailsTheBuildWhenItsPermissionsCannotBeSet(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.shellExec(CONTAINER, "chmod", "--", "a+r", "/usr/local/bin/tool"))
                .thenReturn(new IncusClient.ExecResult(1, "", "chmod: Operation not permitted"));

        var downloaded = Files.writeString(tempDir.resolve("tool"), "#!/bin/sh\n");
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);
        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool");
        dl.setDestinationFile("/usr/local/bin/tool");
        var def = new ToolDef();
        def.setName("plain-file");
        def.setDownloads(List.of(dl));

        assertThrows(RuntimeException.class,
                () -> new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of()));
    }

    /**
     * When {@code chmod -R} fails, as it does on a read-only host resource mounted under the
     * extraction directory, the tree is made readable around the mounts, never through a symlink.
     */
    @Test
    void readableOutsideMountsWalksTheTreeWhenChmodRecursiveFails(@TempDir Path tempDir) throws Exception {
        var tree = Files.createDirectories(tempDir.resolve("opt dir/tool/bin"));
        var file = Files.writeString(tree.resolve("tool"), "x");
        var outside = Files.writeString(tempDir.resolve("outside"), "y");
        Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        Files.setPosixFilePermissions(outside, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        Files.createSymbolicLink(tree.resolve("link"), outside);
        // A chmod that fails its recursive form, the way a read-only mount makes the real one fail
        var bin = Files.createDirectories(tempDir.resolve("bin"));
        var realChmod = new ProcessBuilder("sh", "-c", "command -v chmod").start();
        var chmodPath = new String(realChmod.getInputStream().readAllBytes()).strip();
        assertEquals(0, realChmod.waitFor());
        var fake = Files.writeString(bin.resolve("chmod"),
                "#!/bin/sh\n[ \"$1\" = -R ] && exit 1\nexec " + chmodPath + " \"$@\"\n");
        Files.setPosixFilePermissions(fake, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));

        var root = tempDir.resolve("opt dir").toString();
        var run = new ProcessBuilder("sh", "-c", YamlToolSetup.readableOutsideMounts(root)).redirectErrorStream(true);
        run.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var process = run.start();
        process.getOutputStream().close();
        var output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);

        assertTrue(Files.getPosixFilePermissions(file).contains(PosixFilePermission.OTHERS_READ));
        assertTrue(Files.getPosixFilePermissions(tree).contains(PosixFilePermission.OTHERS_EXECUTE));
        assertFalse(Files.getPosixFilePermissions(outside).contains(PosixFilePermission.OTHERS_READ),
                "a symlink's target outside the tree is left alone");
    }

    @Test
    void destinationFileAndExtractAreBothProcessed(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var downloaded = tempDir.resolve("tool.tar.gz");
        Files.writeString(downloaded, "fake");

        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.tar.gz");
        dl.setDestinationFile("/opt/downloads/tool.tar.gz");
        dl.setExtract("/opt/tool");
        dl.setExtractInContainer(true);

        var def = new ToolDef();
        def.setName("raw-and-expanded");
        def.setDownloads(List.of(dl));

        new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        verify(incus).filePush(downloaded.toString(), CONTAINER, "/opt/downloads/tool.tar.gz");
        verify(incus).filePush(downloaded.toString(), CONTAINER, "/tmp/tool.tar.gz");
        verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"),
                contains("tar xf '/tmp/tool.tar.gz' -C '/opt/tool'"));
    }

    /** A real {@code .tar.gz} in {@code cacheDir}, holding {@code tool/bin/run}. */
    private static Path archive(Path cacheDir, Path scratch) throws Exception {
        var tree = scratch.resolve("tree/tool/bin");
        if (!Files.exists(tree)) {
            Files.createDirectories(tree);
            Files.writeString(tree.resolve("run"), "#!/bin/sh\n");
        }
        var archive = cacheDir.resolve("tool.tar.gz").toAbsolutePath();
        YamlToolSetup.runProcess("tar", "tar", "czf", archive.toString(), "-C", scratch.resolve("tree").toString(), "tool");
        return archive;
    }

    private static ToolDef extractingTool(String name) {
        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.tar.gz");
        dl.setExtract("/opt");
        var def = new ToolDef();
        def.setName(name);
        def.setDownloads(List.of(dl));
        return def;
    }

    @Test
    void aVmsArchiveIsExtractedBesideTheCacheNotInTheHostsTmp(@TempDir Path tempDir) throws Exception {
        var incus = mockIncusWithArch();
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.VM);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        var cacheDir = Files.createDirectory(tempDir.resolve("downloads")).toAbsolutePath();
        var downloaded = archive(cacheDir, Files.createDirectory(tempDir.resolve("scratch")));
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        var mounted = new AtomicReference<Path>();
        doAnswer(invocation -> {
            var source = Path.of(((String) invocation.getArgument(4)).substring("source=".length()));
            mounted.set(source);
            assertTrue(Files.exists(source.resolve("tool/bin/run")), "extracted before the mount");
            return null;
        }).when(incus).deviceAdd(eq(CONTAINER), eq("dl-dir-vm-tool"), eq("disk"), any(HostShare.class), any(String[].class));

        new YamlToolSetup(extractingTool("vm-tool"), downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        // On Fedora /tmp is a tmpfs: a multi-GB IDE extracted there would sit in the host's memory
        assertEquals(cacheDir, mounted.get().getParent());
        assertTrue(mounted.get().getFileName().toString().startsWith("isx-extract-"), mounted.get().toString());
        assertFalse(Files.exists(mounted.get()), "removed once copied");
    }

    @Test
    void aContainersArchiveIsExtractedBesideTheCacheNotInTheHostsTmp(@TempDir Path tempDir) throws Exception {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        var cacheDir = Files.createDirectory(tempDir.resolve("downloads")).toAbsolutePath();
        var downloaded = archive(cacheDir, Files.createDirectory(tempDir.resolve("scratch")));
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        new YamlToolSetup(extractingTool("ct-tool"), downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        var pushed = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus).filePushRecursive(pushed.capture(), eq(CONTAINER), eq("/opt"));
        var source = Path.of(pushed.getValue());
        assertEquals("tool", source.getFileName().toString());
        assertEquals(cacheDir, source.getParent().getParent());
        assertTrue(source.getParent().getFileName().toString().startsWith("isx-extract-"), source.toString());
    }

    @Test
    void anArchiveWithReadOnlyDirectoriesLeavesNoExtractionBehind(@TempDir Path tempDir) throws Exception {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        var cacheDir = Files.createDirectory(tempDir.resolve("downloads")).toAbsolutePath();
        var scratch = Files.createDirectory(tempDir.resolve("scratch"));
        // Directories unpacked as r-x, as some JDK and IDE archives ship them
        var r_x = java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x");
        var bin = scratch.resolve("tree/tool/bin");
        Files.createDirectories(bin);
        Files.writeString(bin.resolve("run"), "#!/bin/sh\n");
        Files.setPosixFilePermissions(bin, r_x);
        Files.setPosixFilePermissions(bin.getParent(), r_x);
        var downloaded = archive(cacheDir, scratch);
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        new YamlToolSetup(extractingTool("ct-tool"), downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        try (var left = Files.list(cacheDir)) {
            assertEquals(List.of(downloaded), left.toList());
        }
    }

    @Test
    void aWorldReadableCachedFileIsLinkedForTheVmMountNotCopied(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.VM);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        var cacheDir = Files.createDirectory(tempDir.resolve("downloads"));
        var downloaded = Files.writeString(cacheDir.resolve("tool.zip"), "fake").toAbsolutePath();
        var mode = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(downloaded, mode);
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);
        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.zip");
        dl.setDestinationFile("/opt/downloads/tool.zip");
        var def = new ToolDef();
        def.setName("vm-file");
        def.setDownloads(List.of(dl));

        var linked = new AtomicReference<Boolean>();
        doAnswer(invocation -> {
            var source = Path.of(((String) invocation.getArgument(4)).substring("source=".length()));
            linked.set(Files.isSameFile(source.resolve("tool.zip"), downloaded));
            return null;
        }).when(incus).deviceAdd(eq(CONTAINER), eq("dl-file-vm-file"), eq("disk"), any(HostShare.class), any(String[].class));

        new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        assertEquals(Boolean.TRUE, linked.get(), "the same file, not a second copy of it");
        assertEquals(mode, Files.getPosixFilePermissions(downloaded));
        assertEquals("fake", Files.readString(downloaded));
    }

    @Test
    void destinationFileStagesCopyForVmWithoutChangingCachePermissions(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.VM);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var cacheDir = Files.createDirectory(tempDir.resolve("downloads"));
        var downloaded = cacheDir.resolve("tool.zip").toAbsolutePath();
        Files.writeString(downloaded, "fake");
        var cachePermissions = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(downloaded, cachePermissions);

        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.zip");
        dl.setDestinationFile("/opt/downloads/tool.zip");

        var def = new ToolDef();
        def.setName("vm-file");
        def.setDownloads(List.of(dl));

        var mountedSource = new AtomicReference<Path>();
        doAnswer(invocation -> {
            var sourceArg = (String) invocation.getArgument(4);
            var source = Path.of(sourceArg.substring("source=".length()));
            mountedSource.set(source);
            assertNotEquals(cacheDir, source);
            assertEquals("fake", Files.readString(source.resolve(downloaded.getFileName())));
            var permissions = Files.getPosixFilePermissions(source.resolve(downloaded.getFileName()));
            assertTrue(permissions.contains(PosixFilePermission.OTHERS_READ));
            return null;
        }).when(incus).deviceAdd(eq(CONTAINER), eq("dl-file-vm-file"), eq("disk"), any(HostShare.class), any(String[].class));

        new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        verify(incus).deviceAdd(eq(CONTAINER), eq("dl-file-vm-file"), eq("disk"), any(HostShare.class), any(String[].class));
        // Waits for a real mountpoint (not merely a leftover directory) and unmounts in the guest
        // before removing the hot-plugged disk device.
        InOrder mountOrder = inOrder(incus);
        mountOrder.verify(incus).deviceAdd(eq(CONTAINER), eq("dl-file-vm-file"), eq("disk"), any(HostShare.class), any(String[].class));
        mountOrder.verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), contains("mountpoint -q"));
        // The directory, the copy and the permissions are one checked exec
        mountOrder.verify(incus).shellExec(CONTAINER, "sh", "-c", String.join("\n",
                "set -e",
                "mkdir -p -- '/opt/downloads'",
                "cp -- '/mnt/isx-download-file/tool.zip' '/opt/downloads/tool.zip'",
                "chmod -- a+r '/opt/downloads/tool.zip'"));
        mountOrder.verify(incus).shellExec(CONTAINER, "sh", "-c",
                "mountpoint -q '/mnt/isx-download-file' && umount '/mnt/isx-download-file'; true");
        mountOrder.verify(incus).deviceRemove(CONTAINER, "dl-file-vm-file");
        mountOrder.verify(incus).shellExec(CONTAINER, "rm", "-rf", "/mnt/isx-download-file");
        assertTrue(org.mockito.Mockito.mockingDetails(incus).getInvocations().stream()
                        .noneMatch(call -> call.getArguments().length > 1
                                && List.of("mkdir", "chmod").contains(call.getArguments()[1])),
                "no mkdir or chmod of their own");
        verify(incus, never()).filePush(any(), any(), any());
        assertEquals(cachePermissions, Files.getPosixFilePermissions(downloaded));
        assertFalse(Files.exists(mountedSource.get()));
    }

    @Test
    void anInterruptedMountWaitStillDetachesTheDevice(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.VM);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        // The build is interrupted while waiting for the mount to appear.
        doAnswer(invocation -> {
            Thread.currentThread().interrupt();
            return null;
        }).when(incus).deviceAdd(eq(CONTAINER), eq("dl-file-vm-file"), eq("disk"), any(HostShare.class), any(String[].class));
        // An Incus request on an interrupted thread fails at once, as a blocking socket does
        var interruptedAtRemove = new AtomicReference<Boolean>();
        doAnswer(invocation -> {
            interruptedAtRemove.set(Thread.currentThread().isInterrupted());
            return null;
        }).when(incus).deviceRemove(CONTAINER, "dl-file-vm-file");

        var downloaded = Files.writeString(tempDir.resolve("tool.zip"), "fake").toAbsolutePath();
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);
        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.zip");
        dl.setDestinationFile("/opt/downloads/tool.zip");
        var def = new ToolDef();
        def.setName("vm-file");
        def.setDownloads(List.of(dl));

        try {
            assertThrows(dev.incusspawn.incus.IncusException.class,
                    () -> new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of()));
            assertEquals(Boolean.FALSE, interruptedAtRemove.get(), "the device is detached on a thread free to ask Incus");
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept for the caller");
        } finally {
            Thread.interrupted();
        }
    }

    // The earlier share would pass for the new one, and its files be copied in place of the new ones
    @Test
    void aVmsDownloadIsRefusedWhileAnEarlierShareIsStillMounted(@TempDir Path tempDir) throws Exception {
        var incus = mockIncusWithArch();
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.VM);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.shellExec(CONTAINER, "rm", "-rf", "/mnt/isx-download")).thenReturn(new IncusClient.ExecResult(
                1, "", "rm: cannot remove '/mnt/isx-download': Device or resource busy"));
        var downloaded = archive(tempDir, Files.createDirectory(tempDir.resolve("scratch")));
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        var refused = assertThrows(dev.incusspawn.incus.IncusException.class,
                () -> new YamlToolSetup(extractingTool("vm-tool"), downloadCache)
                        .install(Container.forBuildSteps(incus, CONTAINER), Map.of()));

        assertTrue(refused.getMessage().contains("Device or resource busy"), refused.getMessage());
        verify(incus, never()).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), contains("cp -a"));
    }

    @Test
    void destinationFileTranslatesVmMountPathOnMac(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.VM);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var cacheDir = Files.createDirectory(tempDir.resolve("downloads"));
        var downloaded = Files.writeString(cacheDir.resolve("tool.zip"), "fake");
        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(downloaded);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.zip");
        dl.setDestinationFile("/opt/downloads/tool.zip");
        var def = new ToolDef();
        def.setName("vm-file");
        def.setDownloads(List.of(dl));

        var originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try (var platform = mockStatic(Platform.class)) {
            platform.when(Platform::isMacOS).thenReturn(true);
            new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());
        } finally {
            System.setProperty("user.home", originalHome);
        }

        verify(incus).deviceAdd(eq(CONTAINER), eq("dl-file-vm-file"), eq("disk"), any(HostShare.class),
                startsWith("source=/host/downloads/isx-mount-"), eq("path=/mnt/isx-download-file"),
                eq("readonly=true"));
    }

    @Test
    void extractInContainerPushesTheArchiveThenExtractsAndLinksInOneCheckedExec(@TempDir Path tempDir) throws Exception {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        // A real archive, so the guest's one script can be run here
        var tree = Files.createDirectories(tempDir.resolve("tree/idea/bin"));
        Files.writeString(tree.resolve("idea"), "#!/bin/sh\n");
        // A space and a quote in the name, which the script, its trap included, must keep one word
        var name = "isx test '" + ProcessHandle.current().pid() + "-" + System.nanoTime() + ".tar.gz";
        var archive = tempDir.resolve(name);
        var tar = new ProcessBuilder("tar", "czf", archive.toString(), "-C", tempDir.resolve("tree").toString(), "idea")
                .redirectErrorStream(true).start();
        tar.getOutputStream().close();
        assertEquals(0, tar.waitFor(), new String(tar.getInputStream().readAllBytes()));

        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(archive);
        var opt = tempDir.resolve("opt dir");
        var link = tempDir.resolve("bin/idea");
        Files.createDirectories(link.getParent());
        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/idea.tar.gz");
        dl.setSha256("abc123");
        dl.setExtract(opt.toString());
        dl.setExtractInContainer(true);
        dl.setLinks(Map.of(opt + "/idea/bin/idea", link.toString()));
        var def = new ToolDef();
        def.setName("idea-backend");
        def.setDownloads(List.of(dl));

        new YamlToolSetup(def, downloadCache).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        var pushedTo = "/tmp/" + name;
        InOrder order = inOrder(incus);
        order.verify(incus).filePush(archive.toString(), CONTAINER, pushedTo);
        var script = org.mockito.ArgumentCaptor.forClass(String.class);
        order.verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), script.capture());
        // Nothing else ran in the guest: no mkdir, rm, chmod or ln of their own
        verify(incus, times(1)).shellExec(anyString(), any(String[].class));
        verify(incus, never()).filePushRecursive(any(), any(), any());

        // What that exec does, in a real shell, with the archive where the push put it
        Files.copy(archive, Path.of(pushedTo));
        try {
            var run = new ProcessBuilder("sh", "-c", script.getValue()).redirectErrorStream(true).start();
            run.getOutputStream().close();
            var output = new String(run.getInputStream().readAllBytes());
            assertEquals(0, run.waitFor(), output);
            assertTrue(Files.exists(opt.resolve("idea/bin/idea")));
            assertEquals(opt.resolve("idea/bin/idea"), Files.readSymbolicLink(link));
            assertFalse(Files.exists(Path.of(pushedTo)), "the archive is removed");

            // A tar that fails fails the exec, and the archive still goes
            Files.writeString(Path.of(pushedTo), "not an archive");
            var failing = new ProcessBuilder("sh", "-c", script.getValue()).redirectErrorStream(true).start();
            failing.getOutputStream().close();
            failing.getInputStream().readAllBytes();
            assertNotEquals(0, failing.waitFor());
            assertFalse(Files.exists(Path.of(pushedTo)));
        } finally {
            Files.deleteIfExists(Path.of(pushedTo));
        }
    }

    @Test
    void downloadWithMatchingArchIsProcessed(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");

        var fakeArchive = tempDir.resolve("tool.tar.gz");
        Files.writeString(fakeArchive, "fake");

        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(fakeArchive);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool-x86_64.tar.gz");
        dl.setSha256("abc123");
        dl.setExtract("/opt");
        dl.setArch("x86_64");

        var def = new ToolDef();
        def.setName("arch-match");
        def.setDownloads(List.of(dl));

        var setup = new YamlToolSetup(def, downloadCache);
        try {
            setup.install(Container.forBuildSteps(incus, CONTAINER), Map.of());
        } catch (RuntimeException ignored) {
            // extraction of fake archive fails
        }

        verify(downloadCache).download(dl.getUrl(), "abc123");
    }

    @Test
    void downloadWithNonMatchingArchIsSkipped(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");

        var downloadCache = mock(DownloadCache.class);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool-aarch64.tar.gz");
        dl.setSha256("abc123");
        dl.setExtract("/opt");
        dl.setArch("aarch64");

        var def = new ToolDef();
        def.setName("arch-skip");
        def.setDownloads(List.of(dl));
        // Declared, so the tool installs on x86_64 without this download, which it skips
        def.setArchitectures(List.of("x86_64", "aarch64"));

        var setup = new YamlToolSetup(def, downloadCache);
        setup.install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        verify(downloadCache, never()).download(anyString(), any());
    }

    @Test
    void downloadWithoutArchIsAlwaysProcessed(@TempDir Path tempDir) throws IOException {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var fakeArchive = tempDir.resolve("tool.tar.gz");
        Files.writeString(fakeArchive, "fake");

        var downloadCache = mock(DownloadCache.class);
        when(downloadCache.download(anyString(), any())).thenReturn(fakeArchive);

        var dl = new ToolDef.DownloadEntry();
        dl.setUrl("https://example.com/tool.tar.gz");
        dl.setSha256("abc123");
        dl.setExtract("/opt");
        // no arch set — should match all

        var def = new ToolDef();
        def.setName("no-arch");
        def.setDownloads(List.of(dl));

        var setup = new YamlToolSetup(def, downloadCache);
        try {
            setup.install(Container.forBuildSteps(incus, CONTAINER), Map.of());
        } catch (RuntimeException ignored) {
            // extraction of fake archive fails
        }

        verify(downloadCache).download(dl.getUrl(), "abc123");
    }

    @Test
    void fileWithoutOwnerSkipsChown() {
        var incus = mockIncusWithArch();
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var file = new ToolDef.FileEntry();
        file.setPath("/tmp/test");
        file.setContent("data");
        // no owner set

        var def = new ToolDef();
        def.setName("no-chown");
        def.setFiles(List.of(file));

        var setup = new YamlToolSetup(def);
        setup.install(Container.forBuildSteps(incus, CONTAINER), java.util.Map.of());

        // writeFile is called, but chown is not
        verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), contains("/tmp/test"));
        verify(incus, never()).shellExec(eq(CONTAINER), eq("chown"), any(), any(), any());
    }

    /** Tool setup's host process leads a session of its own: a build's first Ctrl+C reaches isx alone (#1425). */
    @Test
    void hostProcessIsOutOfTheTerminalsProcessGroup() throws Exception {
        SessionProbe.assumeSession();
        var printed = YamlToolSetup.runProcess("probe", SessionProbe.SH.toArray(String[]::new));
        assertTrue(SessionProbe.leadsItsGroup(printed), "shares the process group of isx, so Ctrl+C reaches it: " + printed);
    }

    @Test
    void anArchiveUnpackingPastALimitIsRefusedInEveryFormat(@TempDir Path tempDir) throws Exception {
        var tree = Files.createDirectories(tempDir.resolve("tree/tool"));
        Files.write(tree.resolve("a"), new byte[4096]);
        Files.write(tree.resolve("b"), new byte[4096]);
        for (var archive : List.of(tar(tempDir, "tool.tar.gz", "-czf"), tar(tempDir, "tool.tar.xz", "-cJf"), zip(tempDir))) {
            // Three entries of 8192 bytes: the tool directory and its two files
            assertEquals(Set.of("a", "b"), names(extract(archive, 3, 8192).resolve("tool")), archive.toString());
            var bytes = assertThrows(IOException.class, () -> extract(archive, 3, 8191));
            assertTrue(bytes.getMessage().contains("unpacks to more than"), bytes.getMessage());
            var entries = assertThrows(IOException.class, () -> extract(archive, 2, 8192));
            assertTrue(entries.getMessage().contains("more than 2 files"), entries.getMessage());
        }
    }

    /** The archive is a pipe that never ends, so only stopping tar while it runs ends the extraction. */
    @Test
    @Timeout(60)
    void anExtractionPastTheLimitIsStoppedWhileItRuns(@TempDir Path tempDir) throws Exception {
        var archive = tempDir.resolve("endless.tar.gz");
        YamlToolSetup.runProcess("mkfifo", "mkfifo", archive.toString());
        var random = new Random(1);
        var writer = Thread.ofVirtual().start(() -> {
            try (var out = new GZIPOutputStream(Files.newOutputStream(archive))) {
                out.write(tarHeader("endless", (byte) '0', 8L << 30, ""));
                var block = new byte[64 * 1024];
                while (true) {
                    random.nextBytes(block);
                    out.write(block);
                }
            } catch (IOException tarWasStopped) {
                // the pipe has no reader any more
            }
        });
        var failure = assertThrows(IOException.class, () -> extract(archive, 10, 1024));
        assertTrue(failure.getMessage().contains("unpacks to more than"), failure.getMessage());
        writer.join();
    }

    /** GNU tar gives a directory its mode once it has left it, and the count while tar runs must still see its files. */
    @ParameterizedTest
    @ValueSource(strings = {"0000300", "0000600"})
    @Timeout(60)
    void aDirectoryClosedToItsOwnerDoesNotHideItsFilesFromTheCount(String mode, @TempDir Path tempDir) throws Exception {
        var archive = tempDir.resolve("closed.tar.gz");
        YamlToolSetup.runProcess("mkfifo", "mkfifo", archive.toString());
        var random = new byte[4 << 20];
        new Random(1).nextBytes(random);
        var stopped = new CountDownLatch(1);
        var writer = Thread.ofVirtual().start(() -> {
            try (var out = new GZIPOutputStream(Files.newOutputStream(archive), true)) {
                out.write(tarHeader("closed/", (byte) '5', 0, "", mode));
                out.write(tarHeader("closed/file", (byte) '0', random.length, ""));
                out.write(random);
                // Within the limit alone, and enough for gzip and tar to pass on what is above
                out.write(tarHeader("other", (byte) '0', random.length / 4, ""));
                out.write(random, 0, random.length / 4);
                out.flush();
                stopped.await();
            } catch (IOException | InterruptedException tarWasStopped) {
                // closing the pipe fails once nothing reads it
            }
        });
        try {
            var failure = assertThrows(IOException.class, () -> extract(archive, 10, random.length / 2));
            assertTrue(failure.getMessage().contains("unpacks to more than"), failure.getMessage());
        } finally {
            stopped.countDown();
        }
        writer.join();
    }

    @Test
    void aDirectoryClosedToItsOwnerIsUnpacked(@TempDir Path tempDir) throws Exception {
        var archive = tempDir.resolve("tool.tar.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(archive))) {
            out.write(tarHeader("closed/", (byte) '5', 0, "", "0000300"));
            out.write(tarHeader("closed/file", (byte) '0', 4096, ""));
            out.write(new byte[4096 + 1024]);
        }
        assertEquals(4096, Files.size(extract(archive, 2, 4096).resolve("closed/file")));
    }

    /** tar writes relative to its directory, so it makes paths that are too long once that directory is before them. */
    @Test
    void aFileBelowAPathTooLongToCountIsRefusedAndDeleted(@TempDir Path tempDir) throws Exception {
        var archive = tempDir.resolve("deep.tar.gz");
        var path = ("d".repeat(200) + "/").repeat(20) + "file\0";
        try (var out = new GZIPOutputStream(Files.newOutputStream(archive))) {
            // A GNU long name: the next header's name is this entry's content
            out.write(tarHeader("././@LongLink", (byte) 'L', path.length(), ""));
            out.write(Arrays.copyOf(path.getBytes(StandardCharsets.US_ASCII), 4096));
            out.write(tarHeader("file", (byte) '0', 4096, ""));
            out.write(new byte[4096 + 1024]);
        }
        var dir = Files.createDirectory(tempDir.resolve("x".repeat(100)));
        // Which step refuses it depends on the host's tar and chmod
        assertThrows(IOException.class, () -> YamlToolSetup.extractOnHost(archive, dir, 100, 1024));
        assertFalse(Files.exists(dir));
    }

    /** The caller deletes in Java, which cannot delete every path tar can write, so the tree must be gone already. */
    @Test
    void anInterruptedExtractionIsStillDeleted(@TempDir Path tempDir) throws Exception {
        Files.writeString(Files.createDirectories(tempDir.resolve("tree/tool")).resolve("file"), "unpacked");
        var archive = tar(tempDir, "tool.tar.gz", "-czf");
        // Filled beforehand, since tar may be stopped before it writes; closed to its owner, so that rm needs the chmod
        var dir = Files.createDirectory(tempDir.resolve("extracted"));
        var closed = Files.createDirectory(dir.resolve("closed"));
        Files.writeString(closed.resolve("file"), "unpacked");
        Files.setPosixFilePermissions(closed, Set.of());
        Thread.currentThread().interrupt();
        try {
            assertThrows(IOException.class, () -> YamlToolSetup.extractOnHost(archive, dir, 10, 1024));
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept for the caller");
        } finally {
            Thread.interrupted();
        }
        assertFalse(Files.exists(dir));
    }

    /** A JDK's cacerts links to the instance's own store: such a link is unpacked as it is. */
    @Test
    void whatTarUnpacksIsKept(@TempDir Path tempDir) throws Exception {
        var tree = Files.createDirectories(tempDir.resolve("tree/tool"));
        Files.createSymbolicLink(tree.resolve("cacerts"), Path.of("/etc/pki/java/cacerts"));
        Files.createSymbolicLink(tree.resolve("up"), Path.of("../../elsewhere"));
        Files.writeString(tree.resolve("dev-disk\\x2duuid.mount"), "unit");
        // -b 512 pads the end with 256 KB of zeros
        var tool = extract(tar(tempDir, "tool.tar.xz", "-b", "512", "-cJf"), 10, 1024).resolve("tool");
        assertEquals("/etc/pki/java/cacerts", Files.readSymbolicLink(tool.resolve("cacerts")).toString());
        assertEquals("../../elsewhere", Files.readSymbolicLink(tool.resolve("up")).toString());
        assertEquals("unit", Files.readString(tool.resolve("dev-disk\\x2duuid.mount")));
    }

    @Test
    void aZipsExecutableStaysExecutable(@TempDir Path tempDir) throws Exception {
        var run = Files.createDirectories(tempDir.resolve("tree/tool")).resolve("run");
        Files.writeString(run, "#!/bin/sh\n");
        assertTrue(run.toFile().setExecutable(true));
        assertTrue(Files.isExecutable(extract(zip(tempDir), 10, 1024).resolve("tool/run")));
    }

    @Test
    void aFifoInAnArchiveIsRefused(@TempDir Path tempDir) throws Exception {
        var tree = Files.createDirectories(tempDir.resolve("tree/tool"));
        YamlToolSetup.runProcess("mkfifo", "mkfifo", tree.resolve("pipe").toString());
        var archive = tar(tempDir, "tool.tar.gz", "-czf");
        var failure = assertThrows(IOException.class, () -> extract(archive, 10, 1024));
        assertTrue(failure.getMessage().contains("tool/pipe"), failure.getMessage());
    }

    /** Held by the host's tar, not by isx: this fails if a host's tar, or the options isx gives it, let one through. */
    @Test
    void aTarCannotWriteOutsideTheDirectory(@TempDir Path tempDir) throws Exception {
        var outside = Files.createDirectory(tempDir.resolve("outside"));
        var parent = tempDir.resolve("parent.tar.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(parent))) {
            out.write(tarHeader("../escape", (byte) '0', 0, ""));
            out.write(new byte[1024]);
        }
        var link = tempDir.resolve("link.tar.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(link))) {
            out.write(tarHeader("link", (byte) '2', 0, outside.toString()));
            out.write(tarHeader("link/escape", (byte) '0', 0, ""));
            out.write(new byte[1024]);
        }
        assertThrows(IOException.class, () -> extract(parent, 10, 1024));
        assertThrows(IOException.class, () -> extract(link, 10, 1024));
        assertFalse(Files.exists(tempDir.resolve("escape")));
        assertEquals(Set.of(), names(outside));
    }

    /** Unpacks {@code archive} into a new directory beside it, within the limits, and returns that directory. */
    private static Path extract(Path archive, int maxEntries, long maxBytes) throws IOException {
        var dir = Files.createTempDirectory(archive.getParent(), "extracted");
        YamlToolSetup.extractOnHost(archive, dir, maxEntries, maxBytes);
        return dir;
    }

    private static Set<String> names(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            return files.map(f -> f.getFileName().toString()).collect(Collectors.toSet());
        }
    }

    /** {@code dir/tree} as a tar archive, by the host's tar; {@code options} end in the one that takes the file's name. */
    private static Path tar(Path dir, String name, String... options) throws IOException {
        var archive = dir.resolve(name);
        var command = new ArrayList<>(List.of("tar"));
        command.addAll(List.of(options));
        command.addAll(List.of(archive.toString(), "-C", dir.resolve("tree").toString(), "tool"));
        YamlToolSetup.runProcess("tar", command.toArray(String[]::new));
        return archive;
    }

    /** {@code dir/tree} as a zip archive with POSIX modes, by the JDK, since not every host has {@code zip}. */
    private static Path zip(Path dir) throws IOException {
        var archive = dir.resolve("tool.zip");
        var tree = dir.resolve("tree");
        try (var zip = FileSystems.newFileSystem(archive, Map.of("create", "true", "enablePosixFileAttributes", "true"));
             var files = Files.walk(tree)) {
            for (var file : files.filter(f -> !f.equals(tree)).toList()) {
                Files.copy(file, zip.getPath(tree.relativize(file).toString()), StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        return archive;
    }

    private static byte[] tarHeader(String name, byte type, long size, String linkName) {
        return tarHeader(name, type, size, linkName, "0000644");
    }

    private static byte[] tarHeader(String name, byte type, long size, String linkName, String mode) {
        var header = new byte[512];
        put(header, 0, name);
        put(header, 100, mode);
        put(header, 108, "0000000");
        put(header, 116, "0000000");
        put(header, 124, String.format("%011o", size));
        put(header, 136, "00000000000");
        put(header, 148, "        ");
        header[156] = type;
        put(header, 157, linkName);
        put(header, 257, "ustar\00000");
        int sum = 0;
        for (byte b : header) sum += b;
        put(header, 148, String.format("%06o\0", sum));
        return header;
    }

    private static void put(byte[] header, int at, String value) {
        var bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, header, at, bytes.length);
    }
}
