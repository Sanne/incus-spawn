package dev.incusspawn.graal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The guard's CLI-only heap types are on the CLI's class path, never on {@code common}'s, so their
 * names are resolved here: a class renamed or moved would leave the check matching nothing while a
 * live instance of it reached the image heap. The {@code common} types are resolved by
 * {@code BakedHostStateFeatureTest}.
 */
class BakedHostStateCliClassesTest {

    @Test
    void everyCliForbiddenHeapTypeIsOnTheCliClassPath() throws Exception {
        for (var className : BakedHostStateFeature.CLI_FORBIDDEN_HEAP_TYPES) {
            assertNotNull(Class.forName(className, false, getClass().getClassLoader()), className);
        }
    }
}
