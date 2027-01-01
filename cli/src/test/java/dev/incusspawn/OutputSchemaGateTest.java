package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A listing command declares its fields once, in an {@code OutputSchema} (common/util), which
 * prints every format. One that lays out its own {@code Report.table} beside the records it gives
 * {@code OutputFormat} names each field twice, and the two names drift apart (#3938).
 */
class OutputSchemaGateTest {

    private static final Path COMMANDS = Path.of("src/main/java/dev/incusspawn/command");

    /** Files not on a schema, each with why. One that moves to a schema leaves this list. */
    private static final Map<String, String> EXEMPT = Map.of(
            "ListCommand.java", "to be moved (#3938)",
            "ProxyCommand.java", "to be moved (#3938)",
            "TemplatesCommand.java", "to be moved (#3938)",
            "ToolsCommand.java", "to be moved (#3938)",
            "AccountCommand.java", "its rows carry lists of instances under them, which are not columns",
            "OverviewCommand.java", "its columns each sum up several of its fields");

    @Test
    void onlyExemptCommandsNameTheirFieldsTwice() throws IOException {
        var twice = new TreeSet<String>();
        try (Stream<Path> files = Files.walk(COMMANDS)) {
            for (var file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                var text = Files.readString(file);
                if (text.contains("OutputFormat.parse(") || text.contains("OutputFormat.resolve(")) {
                    if (text.contains("Report.table(")) twice.add(file.getFileName().toString());
                }
            }
        }
        assertEquals(new TreeSet<>(EXEMPT.keySet()), twice,
                "declare a listing's fields in an OutputSchema, and remove a file from EXEMPT once it does");
    }
}
