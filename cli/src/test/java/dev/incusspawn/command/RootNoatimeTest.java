package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.MachineType;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** #2860: a container's root is mounted noatime at every boot, as a VM's fstab mounts its own. */
class RootNoatimeTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");

    /** Runs the build's script against a scratch root, with a systemctl that records what it enables. */
    private static String runScript(Path root) throws Exception {
        return runScript(root, new ImageDef());
    }

    private static String runScript(Path root, ImageDef imageDef) throws Exception {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        GuestProvisioning.mountRootNoatime(new Container(incus, "test"), MachineType.CONTAINER, imageDef);
        var captor = ArgumentCaptor.forClass(String[].class);
        verify(incus).shellExec(eq("test"), captor.capture());
        var script = String.join(" ", captor.getValue());
        assertTrue(script.startsWith("sh -c set -e\n"), script);

        Files.createDirectories(root.resolve("bin"));
        Files.writeString(root.resolve("bin/systemctl"), "#!/bin/sh\necho \"$*\" > " + root.resolve("enabled") + "\n");
        root.resolve("bin/systemctl").toFile().setExecutable(true);
        var run = new ProcessBuilder("sh", "-c", script.substring("sh -c ".length())
                .replace("'/etc/", "'" + root + "/etc/")).redirectErrorStream(true);
        run.environment().put("PATH", root.resolve("bin") + ":" + System.getenv("PATH"));
        var process = run.start();
        process.getOutputStream().close();
        var output = new String(process.getInputStream().readAllBytes());
        process.waitFor();
        assertEquals(0, process.exitValue(), output);
        return output;
    }

    @Test
    void aContainerBuildInstallsAndEnablesTheUnitThatRemountsItsRootNoatime(@TempDir Path root) throws Exception {
        runScript(root);

        var unit = Files.readString(root.resolve("etc/systemd/system/isx-root-noatime.service"));
        // A bind remount: a plain one fails on a container's idmapped root.
        assertTrue(unit.contains("\nExecStart=mount -o remount,bind,noatime /\n"), unit);
        assertTrue(unit.contains("\nConditionVirtualization=container\n"), unit);
        // Early in boot, before the services that read the root.
        assertTrue(unit.contains("\nDefaultDependencies=no\n"), unit);
        assertTrue(unit.contains("\nWantedBy=local-fs.target"), unit);
        assertEquals("enable isx-root-noatime.service", Files.readString(root.resolve("enabled")).strip());
    }

    @Test
    void aTemplateThatMasksTheUnitKeepsItMasked(@TempDir Path root) throws Exception {
        // mask_services runs before it in both build paths; enabling a masked unit would fail the build.
        var unit = root.resolve("etc/systemd/system/isx-root-noatime.service");
        Files.createDirectories(unit.getParent());
        Files.createSymbolicLink(unit, Path.of("/dev/null"));

        runScript(root);

        assertEquals(Path.of("/dev/null"), Files.readSymbolicLink(unit));
        assertFalse(Files.exists(root.resolve("enabled")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"isx-root-noatime.service", "isx-root-noatime"})
    void aTemplateThatMasksTheUnitItsParentInstalledGetsItMasked(String listed, @TempDir Path root) throws Exception {
        // systemctl mask cannot replace the parent's unit file, so the build masks it in its place.
        // mask_services may name it bare, as systemctl takes it.
        var unit = root.resolve("etc/systemd/system/isx-root-noatime.service");
        Files.createDirectories(unit.getParent());
        Files.writeString(unit, GuestProvisioning.ROOT_NOATIME_UNIT_CONTENT);
        var imageDef = new ImageDef();
        imageDef.setMaskServices(List.of(listed));

        runScript(root, imageDef);

        assertEquals(Path.of("/dev/null"), Files.readSymbolicLink(unit));
        assertEquals("disable isx-root-noatime.service", Files.readString(root.resolve("enabled")).strip());
    }

    @Test
    void aVmBuildLeavesItsRootToTheImagesFstab() {
        var incus = mock(IncusClient.class);

        GuestProvisioning.mountRootNoatime(new Container(incus, "test"), MachineType.VM, new ImageDef());

        verifyNoInteractions(incus);
    }

    @Test
    void bothBuildPathsInstallIt() throws Exception {
        // A template built from a parent that predates the unit gets it too. The build has no
        // fake guest to run (see BuildCommandAccountsWiringTest), so this reads the source.
        var src = Files.readString(Path.of("src/main/java/dev/incusspawn/command/BuildCommand.java"));
        for (var method : List.of("void buildFromParent(", "void buildFromScratch(")) {
            int start = src.indexOf(method);
            assertTrue(start >= 0, method);
            var body = src.substring(start, src.indexOf("\n    }\n", start));
            assertTrue(body.contains("mountRootNoatime(container, machineType, imageDef)"), method);
        }
    }
}
