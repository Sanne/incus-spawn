package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a command printed is a {@code Printed}, which scrubs itself wherever it becomes text (#3163,
 * design/terminal.md "What a command printed is a type").
 * {@code Printed.forParsing} gives it raw, and the compiler cannot tell where that goes, so this test
 * refuses it in a statement that shows, logs or throws. It reads one statement at a time: a raw value
 * kept in a variable and shown later passes, which stays a rule ({@code .claude/rules/terminal-output.md}).
 * It refuses a scrub of it too: only the {@code Printed} knows where the output was cut (#3594).
 */
class PrintedGateTest {

    /** {@code forParsing()} in the same statement as an error, a log line or a message, on either side of it. */
    private static final String SHOWS = "\\bnew\\s+\\w*(?:Exception|Unavailable|ToolError)\\s*\\(|\\bthrow\\b"
            + "|\\b(?:ClientLog|ProxyLog|McpLog|Warnings)\\s*\\.\\s*\\w+\\s*\\("
            + "|\\bBuildOutput\\s*\\.\\s*\\w+\\s*\\("
            + "|\\bTerminalText\\s*\\.\\s*\\w+\\s*\\("
            + "|(?<![.\\w])(?:line|lines|plain|exact|toCopy|format)\\s*\\(";
    /** What makes a scrub or a new {@code Printed} of raw output, which no longer knows where it was cut (#3594). */
    private static final String FORGETS_THE_CUT = "\\bscrub(?:Guest|Text|OwnText)\\s*\\(|\\bPrinted\\s*\\.\\s*\\w+\\s*\\(";
    static final Pattern SHOWN_RAW = Pattern.compile(
            "(?:" + SHOWS + "|" + FORGETS_THE_CUT + ")[^;{}]*\\.\\s*forParsing\\s*\\(\\s*\\)|::\\s*forParsing\\b"
                    + "|(?:" + SHOWS + ")(?:(?!\\bscrubGuest\\b)[^;{}])*\\.\\s*toScrub\\s*\\(\\s*\\)");

    @Test
    void rawOutputIsNotShown() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var uses = found(source.getValue());
            if (!uses.isEmpty()) strays.append(source.getKey()).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "join the Printed itself, or take a part of its scrubbed(); forParsing() is for code that reads a value, and a scrub takes toScrub()");
    }

    @Test
    void theGateSeesRawOutputInAMessage() {
        assertEquals(List.of(1, 2, 3, 4, 5, 7, 11, 12, 13, 14, 15, 16, 17), found("""
                throw new IncusException("no: " + r.stderr().forParsing());
                return new IOException(r.stderr().forParsing().strip());
                BuildOutput.warn(line(r.stdout().forParsing()));
                ClientLog.debug("ran: " + r.stdout().forParsing());
                var t = line(r.stderr().forParsing());
                var ok = parse(r.stdout().forParsing());
                var s = Optional.of(r.stderr()).map(Printed::forParsing);
                var p = r.stdout().forParsing().lines().toList();
                BuildOutput.guestStreams(r.stdout(), r.stderr());
                throw new IncusException("no: " + r.stderr());
                var e = exact(r.stderr().forParsing());
                var c = toCopy(r.stdout().forParsing());
                return new ToolError(Code.UNAVAILABLE, "no: " + r.stderr().forParsing());
                McpLog.log("no: " + r.stderr().forParsing());
                var s = SecretRedactor.scrubGuest(r.stdout().forParsing());
                var a = Printed.of(first + r.stderr().forParsing());
                throw new IncusException("no: " + r.stderr().toScrub());
                var b = SecretRedactor.scrubGuest(r.stdout().toScrub());
                """));
    }

    private static List<Integer> found(String source) {
        return RawOutputGateTest.lines(SHOWN_RAW, RawOutputGateTest.blank(source));
    }
}
