package dev.incusspawn.command;

import dev.incusspawn.incus.BtrfsUsage;
import dev.incusspawn.incus.NoHostBtrfs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A test that names a pool never reads or changes the machine's btrfs (#3917). Here rather than in
 * common, so it also shows that the common test-jar carries {@link NoHostBtrfs} to the modules using it.
 */
class HostBtrfsGateTest {

    @Test
    void aPoolsStatusIsNotReadFromTheHost() {
        assertEquals(BtrfsUsage.QgroupStatus.UNAVAILABLE, BtrfsUsage.repairIfInconsistent("gate-status"));
        assertTrue(NoHostBtrfs.keptFromHost().contains("gate-status"));
    }

    /** On macOS these go to the appliance's agent, whose socket is under the test home. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void noBtrfsCommandRunsOnTheHost() {
        var mount = BtrfsUsage.POOL_MOUNT_PREFIX + "gate-command";
        assertEquals(Map.of(), BtrfsUsage.probe("gate-command", false));
        assertTrue(NoHostBtrfs.keptFromHost().contains("sudo -n btrfs subvolume list " + mount));
        BtrfsUsage.rescan("gate-command");
        assertTrue(NoHostBtrfs.keptFromHost().contains("sudo -n btrfs quota rescan " + mount));
    }
}
