package dev.incusspawn;

import io.quarkus.runtime.annotations.RegisterForReflection;
import org.aesh.command.CommandDefinition;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Arguments;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A command with subcommands that also takes a positional value, such as {@code isx workshop
 * <template>} beside {@code isx workshop review}, is routed to itself only when aesh finds its
 * {@code @Argument} field by reflection ({@code LazyRouteResolver.hasArguments}). The JVM always
 * answers; a native image answers only for fields registered for reflection, so without the
 * registration the released binary says the value "is not a subcommand" while every JVM test
 * passes (#3339).
 */
class GroupCommandArgumentReflectionTest {

    @Test
    void aGroupCommandWithItsOwnPositionalRegistersItsFieldsForReflection() {
        var unregistered = new ArrayList<String>();
        var seen = new ArrayList<Class<?>>();
        var queue = new ArrayDeque<Class<?>>(List.of(IncusSpawn.IncusSpawnCommand.class));
        while (!queue.isEmpty()) {
            var command = queue.poll();
            if (seen.contains(command)) continue;
            seen.add(command);
            var children = command.getAnnotation(CommandDefinition.class).groupCommands();
            queue.addAll(List.of(children));
            if (children.length == 0) continue;
            var positional = false;
            for (var c = command; c != null && c != Object.class; c = c.getSuperclass()) {
                for (var field : c.getDeclaredFields()) {
                    positional |= field.isAnnotationPresent(Argument.class) || field.isAnnotationPresent(Arguments.class);
                }
            }
            var registration = command.getAnnotation(RegisterForReflection.class);
            if (positional && (registration == null || !registration.fields())) unregistered.add(command.getName());
        }
        assertTrue(seen.size() > 10, "the walk reached the command tree: " + seen);
        assertEquals(List.of(), unregistered,
                "a group command with its own @Argument needs @RegisterForReflection(fields = true)");
    }
}
