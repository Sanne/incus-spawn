package dev.incusspawn.graal;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The guard's CLI-only heap types are on the CLI's class path, never on {@code common}'s, so their
 * names are resolved here: a class renamed or moved would leave the check matching nothing while a
 * live instance of it reached the image heap. The {@code common} types are resolved by
 * {@code BakedHostStateFeatureTest}.
 */
class BakedHostStateCliClassesTest {

    @Test
    void everyCliForbiddenHeapTypeIsAConcreteClassOnTheCliClassPath() throws Exception {
        for (var className : BakedHostStateFeature.CLI_FORBIDDEN_HEAP_TYPES) {
            var type = Class.forName(className, false, getClass().getClassLoader());
            // The guard compares an object's own class name, which is never an abstract class's
            assertFalse(Modifier.isAbstract(type.getModifiers()), className + " is abstract: list its subclasses");
        }
    }
}
