package dev.incusspawn.graal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The guard's tamboui classes, the Windows-only ones, are on the CLI's class path, never on
 * {@code common}'s. The native build fails when it cannot find one, and resolving their names here
 * shows a class tamboui renamed or moved in {@code mvn test}, before any native build. The guard's
 * ArC classes, which the native build may miss by design, are resolved by
 * {@code ReachabilityGuardFeatureTest}, since ArC is on {@code common}'s test class path.
 */
class ReachabilityGuardCliClassesTest {

    @Test
    void everyWindowsOnlyClassTheGuardNamesIsOnTheCliClassPath() throws Exception {
        for (var className : ReachabilityGuardFeature.CLI_WINDOWS_ONLY_CLASSES) {
            assertNotNull(Class.forName(className, false, getClass().getClassLoader()), className);
        }
    }

    @Test
    void everyLinuxOnlyCliClassTheGuardNamesIsOnTheCliClassPath() throws Exception {
        for (var className : ReachabilityGuardFeature.CLI_MACOS_FORBIDDEN_CLASSES) {
            assertNotNull(Class.forName(className, false, getClass().getClassLoader()), className);
        }
    }
}
