package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A command in a guest is started through {@code GuestExec} (common {@code incus}), whose staged
 * builder makes how long its caller waits a choice: {@code within} a limit, or {@code unbounded}
 * with why (#3193, design/host-processes.md "Guest commands take a time limit too").
 * The older {@code IncusClient} entry points choose nothing, and root in a guest can make any of
 * them wait forever, so this test keeps them out: they appear only in {@code IncusClient}, which
 * declares them, in {@code GuestExec}, which runs through them, and in the files {@link #EXEMPT}
 * names, each with why. An entry that no longer calls one fails too, so the list only shrinks.
 * {@code IncusClient.execProbe} takes its limit already, and is not one of them.
 */
class GuestExecGateTest {

    /** A call of, or a reference to, an entry point that does not ask how long to wait. */
    static final Pattern OLDER_ENTRY_POINT = Pattern.compile(
            "(?:\\.|::)\\s*(?:shellExec|shellExecWithin|shellExecInteractive|shellExecStreaming"
                    + "|shellExecInteractiveAsUser|execInContainer|execScriptAsUser|execBidirectional)\\b\\s*\\(?");

    private static final List<String> HELPERS = List.of(
            "common/src/main/java/dev/incusspawn/incus/IncusClient.java",
            "common/src/main/java/dev/incusspawn/incus/GuestExec.java");

    /** Who may still call them, each with why. */
    static final Map<String, String> EXEMPT = Map.of(
            "common/src/main/java/dev/incusspawn/incus/Container.java",
            "its helpers are how build steps run, and the start path's account re-derive runs through them too:"
                    + " they move once each says which it is (#3193's remaining step)");

    @Test
    void guestCommandsStartThroughGuestExec() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var path = source.getKey();
            if (HELPERS.contains(path) || EXEMPT.containsKey(path)) continue;
            var uses = RawOutputGateTest.lines(OLDER_ENTRY_POINT, RawOutputGateTest.blank(source.getValue()));
            if (!uses.isEmpty()) strays.append(path).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "run a guest command through GuestExec.in(incus, name), choosing within(limit) or unbounded(why);"
                        + " a file that cannot yet goes in EXEMPT with why");
    }

    @Test
    void everyExemptFileStillCallsOne() throws IOException {
        var sources = RawOutputGateTest.sources("src/main/java");
        var unneeded = new StringBuilder();
        for (var path : new TreeMap<>(EXEMPT).keySet()) {
            var source = sources.get(path);
            if (source == null || RawOutputGateTest.lines(OLDER_ENTRY_POINT, RawOutputGateTest.blank(source)).isEmpty()) {
                unneeded.append(path).append('\n');
            }
        }
        assertEquals("", unneeded.toString(), "drop these from EXEMPT: they no longer call an older entry point");
    }

    @Test
    void theGateSeesEveryOlderEntryPoint() {
        var source = """
                incus.shellExec(name, "true");
                incus.shellExecWithin(name, limit, 10, "true");
                incus.shellExecInteractive(name, "true");
                incus.shellExecStreaming(name, out, err, "true");
                incus.shellExecInteractiveAsUser(name, "agentuser", "true");
                incus.execInContainer(name, "agentuser", "true");
                incus.execScriptAsUser(name, "agentuser", "true", null, out, err);
                incus.execBidirectional(name, 0, 0, "/", argv, in, out, err);
                Function<String, ?> f = incus::shellExec;
                incus.execProbe(name, 1000, "/home/agentuser", script, out, limit);
                // incus.shellExec(name, "in a comment");
                String s = "incus.shellExec(";
                GuestExec.in(incus, name).unbounded("why").root("true").captureEnds();
                """;
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9), RawOutputGateTest.lines(OLDER_ENTRY_POINT, RawOutputGateTest.blank(source)));
    }
}
