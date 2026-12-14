package dev.incusspawn.config;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.MachineType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A {@code copy} host resource lands at its {@code path:}, whatever the source is called. */
class HostResourceCopyTest {

    @Test
    void aCopiedDirectoryLandsAtItsPathWhenItsNameDiffers(@TempDir Path tmp) throws Exception {
        var source = Files.createDirectories(tmp.resolve("mydotfiles"));
        Files.writeString(source.resolve("vimrc"), "set nu");
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, "", ""));

        HostResourceSetup.applyForBuild(incus, Container.forBuildSteps(incus, "b"),
                List.of(new ImageDef.HostResource(source.toString(), "~/.dotfiles", "copy")), MachineType.CONTAINER);

        // Pushed into the parent instead, it would sit at ~/mydotfiles and the chown of ~/.dotfiles would fail
        verify(incus).filePushDirectory(source.toString(), "b", "/home/agentuser/.dotfiles");
        verify(incus, never()).filePushRecursive(anyString(), eq("b"), anyString());
    }
}
