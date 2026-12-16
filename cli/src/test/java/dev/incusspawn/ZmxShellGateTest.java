package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every interactive shell isx opens goes through {@code ZmxSocketForward.interactiveShell}, which
 * keeps host zmx's links to the instance's sessions current while the shell runs and once it
 * returns (#1832). Host zmx reaches a session only through a link isx made to that session's own
 * socket, so a shell opened past it leaves host zmx with no link to the session the shell made, or
 * a link to the one it replaced. Only the files that declare and run the shell may call
 * {@code IncusClient.interactiveShell} directly.
 */
class ZmxShellGateTest {

    /** A call of, or a reference to, an {@code interactiveShell} of {@code IncusClient}'s. */
    static final Pattern DIRECT_SHELL = Pattern.compile("(?<!ZmxSocketForward)(?:\\.|::)\\s*interactiveShell\\b");

    private static final List<String> HELPERS = List.of(
            "common/src/main/java/dev/incusspawn/incus/IncusClient.java",
            "common/src/main/java/dev/incusspawn/incus/InteractiveShell.java",
            "common/src/main/java/dev/incusspawn/lifecycle/ZmxSocketForward.java");

    @Test
    void everyShellKeepsHostZmxLinked() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var path = source.getKey();
            if (HELPERS.contains(path)) continue;
            var uses = RawOutputGateTest.lines(DIRECT_SHELL, RawOutputGateTest.blank(source.getValue()));
            if (!uses.isEmpty()) strays.append(path).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "open a shell through ZmxSocketForward.interactiveShell, which keeps host zmx's links to its sessions current");
    }

    @Test
    void theGateSeesADirectShellAndLetsTheHelperThrough() {
        var source = """
                incus.interactiveShell(name, "agentuser", prep, menu);
                tui.incus.interactiveShell(name, "agentuser", prep,
                Runnable r = incus::interactiveShell;
                ZmxSocketForward.interactiveShell(incus, name, "agentuser", prep, menu);
                // incus.interactiveShell(name) in a comment
                String s = "incus.interactiveShell(";
                """;
        assertEquals(List.of(1, 2, 3), RawOutputGateTest.lines(DIRECT_SHELL, RawOutputGateTest.blank(source)));
        assertTrue(DIRECT_SHELL.matcher("x.interactiveShell(").find());
    }
}
