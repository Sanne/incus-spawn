package dev.incusspawn.graal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The guard's library classes for the CLI are on the CLI's class path, never on {@code common}'s,
 * and the native build passes a check whose class it cannot find. So their names are resolved
 * here: a class tamboui renamed or moved would leave the check passing with the code it guards in
 * the binary.
 */
class ReachabilityGuardCliClassesTest {

    @Test
    void everyWindowsOnlyClassTheGuardNamesIsOnTheCliClassPath() throws Exception {
        for (var className : ReachabilityGuardFeature.CLI_WINDOWS_ONLY_CLASSES) {
            assertNotNull(Class.forName(className, false, getClass().getClassLoader()), className);
        }
    }
}
