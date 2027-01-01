package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalOutput;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

/** What a command writes to each stream of a terminal, for a test that stdout holds only the results. */
record StdoutAndStderr(String stdout, String stderr) {

    static StdoutAndStderr of(Callable<?> command) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        try (var bound = BuildOutput.bind(TerminalOutput.to(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)))) {
            command.call();
        }
        return new StdoutAndStderr(out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }
}
