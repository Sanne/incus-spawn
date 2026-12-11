package dev.incusspawn.command;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A container's root is mounted {@code noatime} by a liblxc mount hook in the {@code raw.lxc} the
 * build writes (#3026), never by anything in the guest.
 */
class ContainerRootNoatimeTest {

    private static final Pattern LXC_KEY_LINE = Pattern.compile("lxc\\.[a-z.]+ =( .*)?");

    /** Incus takes {@code raw.lxc} whole: one key per line, the capability line as it always was. */
    @Test
    void theRawLxcValueKeepsTheCapabilityLineAndAddsTheHookOnItsOwnLine() {
        var lines = BuildCommand.CONTAINER_RAW_LXC.lines().toList();
        assertEquals(List.of("lxc.cap.drop =", BuildCommand.ROOT_NOATIME_HOOK), lines);
        for (var line : lines) {
            assertTrue(LXC_KEY_LINE.matcher(line).matches(), line);
        }
        assertTrue(BuildCommand.ROOT_NOATIME_HOOK.startsWith("lxc.hook.mount = "), BuildCommand.ROOT_NOATIME_HOOK);
        assertTrue(BuildCommand.ROOT_NOATIME_HOOK.endsWith("|| true\""), BuildCommand.ROOT_NOATIME_HOOK);
    }

    /** Both build paths send this one map, from scratch with the idmap and from a parent without it. */
    @Test
    void bothBuildPathsSetTheSameRawLxc() {
        assertEquals(BuildCommand.CONTAINER_RAW_LXC, BuildCommand.containerSecurityConfig(true).get("raw.lxc"));
        assertEquals(BuildCommand.CONTAINER_RAW_LXC, BuildCommand.containerSecurityConfig(false).get("raw.lxc"));
    }

    /**
     * The hook run as liblxc runs a version 1 hook (Incus sets {@code lxc.hook.version = 1}):
     * {@code sh -c "exec <value>"}, the root's path in {@code LXC_ROOTFS_MOUNT}. The path reaches
     * {@code mount} as one argument, unparsed, and a mount that fails does not fail the hook, which would
     * refuse the container's start.
     */
    @Test
    void theHookBindRemountsTheRootAndNeverFailsTheStart(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        stub(dir, "mount", "for a in \"$@\"; do echo \"[$a]\"; done > '" + log + "'; exit 32");
        // Spaces and shell syntax reach mount as they are, never parsed as code
        var rootfs = "/var/lib/incus/storage-pools/a pool/containers/c$1 \"`x`\"/rootfs";

        assertEquals(0, runHook(dir, rootfs));
        assertEquals("[-o]\n[remount,bind,noatime]\n[" + rootfs + "]\n", Files.readString(log));
    }

    private static int runHook(Path dir, String rootfs) throws Exception {
        var command = BuildCommand.ROOT_NOATIME_HOOK.substring("lxc.hook.mount = ".length());
        // Its output is not read, so it goes nowhere and the wait below is the only limit
        var shell = new ProcessBuilder("sh", "-c", "exec " + command)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        shell.environment().put("PATH", dir + ":/usr/bin:/bin");
        shell.environment().put("LXC_ROOTFS_MOUNT", rootfs);
        var run = shell.start();
        if (!run.waitFor(30, TimeUnit.SECONDS)) {
            run.destroyForcibly();
            fail("the hook did not exit within 30 s");
        }
        return run.exitValue();
    }

    private static void stub(Path dir, String name, String body) throws Exception {
        var file = dir.resolve(name);
        Files.writeString(file, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }
}
