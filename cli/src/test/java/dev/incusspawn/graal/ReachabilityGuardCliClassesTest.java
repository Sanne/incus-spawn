package dev.incusspawn.graal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The guard's tamboui classes, the Windows-only ones, are on the CLI's class path, never on
 * {@code common}'s, and the native build passes a check whose class it cannot find. So their names
 * are resolved here: a class tamboui renamed or moved would leave the check passing with the code
 * it guards in the binary. The guard's ArC classes are resolved by {@code ReachabilityGuardFeatureTest},
 * since ArC is on {@code common}'s test class path.
 */
class ReachabilityGuardCliClassesTest {

    @Test
    void everyWindowsOnlyClassTheGuardNamesIsOnTheCliClassPath() throws Exception {
        for (var className : ReachabilityGuardFeature.CLI_WINDOWS_ONLY_CLASSES) {
            assertNotNull(Class.forName(className, false, getClass().getClassLoader()), className);
        }
    }
}
