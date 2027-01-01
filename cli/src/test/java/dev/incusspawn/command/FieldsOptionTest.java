package dev.incusspawn.command;

import dev.incusspawn.IncusSpawn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** What a TAB offers in {@code --fields} (#3938), on the commands that take it. */
@ExtendWith(IsolatedHome.class)
class FieldsOptionTest {

    private static List<String> complete(String... words) {
        var bytes = new ByteArrayOutputStream();
        Completers.answer(IncusSpawn.IncusSpawnLinuxCommand.class, Arrays.asList(words), new PrintStream(bytes, true, StandardCharsets.UTF_8));
        return bytes.toString(StandardCharsets.UTF_8).lines().map(l -> l.split("\t", 2)[0]).toList();
    }

    @Test
    void offersEachFieldOfTheCommand() {
        assertEquals(List.of("agent", "on_host", "preferred", "title"), complete("agent", "--fields", ""));
        assertEquals(List.of("--fields=proposals"), complete("workshop", "list", "--fields=p"));
    }

    @Test
    void offersTheNextFieldOfAList() {
        assertEquals(List.of("--fields=agent,on_host"), complete("agent", "--fields=agent,o"));
        assertEquals(List.of("agent,on_host", "agent,preferred", "agent,title"), complete("agent", "--fields", "agent,"),
                "never one named before");
    }
}
