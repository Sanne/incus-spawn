package dev.incusspawn.command;

import dev.incusspawn.vm.VmManager.StopResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code isx vm stop} exits 1 on a failed stop always, and 4 on a signalled one only with --require-clean. */
class VmStopExitCodeTest {

    @Test
    void aFailedStopExitsOneWithOrWithoutTheFlag() {
        assertEquals(1, VmCommand.Stop.exitCode(StopResult.FAILED, false));
        assertEquals(1, VmCommand.Stop.exitCode(StopResult.FAILED, true));
    }

    @Test
    void aSignalledStopExitsFourOnlyWithTheFlag() {
        assertEquals(0, VmCommand.Stop.exitCode(StopResult.SIGNALLED, false));
        assertEquals(VmCommand.Stop.EXIT_SIGNALLED, VmCommand.Stop.exitCode(StopResult.SIGNALLED, true));
    }

    @Test
    void aCleanOrNeededStopSucceeds() {
        for (var requireClean : new boolean[] {false, true}) {
            assertEquals(0, VmCommand.Stop.exitCode(StopResult.SHUT_DOWN, requireClean));
            assertEquals(0, VmCommand.Stop.exitCode(StopResult.NOT_RUNNING, requireClean));
        }
    }
}
