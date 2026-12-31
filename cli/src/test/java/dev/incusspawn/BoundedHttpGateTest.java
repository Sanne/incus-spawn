package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * isx's own HTTP requests go through {@code BoundedHttp} (common {@code util}), which limits the wait
 * for the body as well as for the headers (#3642, design/host-processes.md "isx's own HTTP requests
 * limit the wait for the body"). {@code HttpRequest.timeout} looks like such a limit and ends once the
 * headers arrive, a mistake fixed three times on {@code main} before this. A request cannot be sent
 * without saying what reads its body, so this fails whatever names one of the JDK's body readers
 * outside {@code BoundedHttp} and the files {@link #EXEMPT} names, each with why.
 */
class BoundedHttpGateTest {

    static final Pattern READS_A_BODY = Pattern.compile("\\bBodyHandlers?\\b|\\bBodySubscribers?\\b|\\bsendAsync\\s*\\(");

    private static final String HELPER = "common/src/main/java/dev/incusspawn/util/BoundedHttp.java";

    /** Who may still send a request without {@code BoundedHttp}, each with why. */
    static final Map<String, String> EXEMPT = Map.of(
            "common/src/main/java/dev/incusspawn/tool/DownloadCache.java",
            "streams a download to its file, and its own idle watchdog limits the wait for the body",
            "cli/src/main/java/dev/incusspawn/command/MavenMirrorProbe.java",
            "one deadline covers all of a check's requests, their bodies included");

    @Test
    void requestsGoThroughBoundedHttp() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var path = source.getKey();
            if (path.equals(HELPER) || EXEMPT.containsKey(path)) continue;
            var uses = RawOutputGateTest.lines(READS_A_BODY, RawOutputGateTest.blank(source.getValue()));
            if (!uses.isEmpty()) strays.append(path).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "send an HTTP request through BoundedHttp.send(...): HttpRequest.timeout ends once the headers arrive,"
                        + " so the body has no limit; a file that cannot use it goes in EXEMPT with why");
    }

    @Test
    void everyExemptFileStillReadsABodyItself() throws IOException {
        var sources = RawOutputGateTest.sources("src/main/java");
        var unneeded = new StringBuilder();
        for (var path : new TreeMap<>(EXEMPT).keySet()) {
            var source = sources.get(path);
            if (source == null || RawOutputGateTest.lines(READS_A_BODY, RawOutputGateTest.blank(source)).isEmpty()) {
                unneeded.append(path).append('\n');
            }
        }
        assertEquals("", unneeded.toString(), "drop these from EXEMPT: they no longer read a body themselves");
    }

    @Test
    void theGateSeesEveryWayToReadABody() {
        var source = """
                client.send(request, HttpResponse.BodyHandlers.ofString());
                client.send(request, info -> HttpResponse.BodySubscribers.discarding());
                client.sendAsync(request, handler);
                HttpResponse.BodyHandler<String> handler;
                // BodyHandlers in a comment
                HttpRequest.BodyPublishers.ofString("{}");
                """;
        assertEquals(List.of(1, 2, 3, 4), RawOutputGateTest.lines(READS_A_BODY, RawOutputGateTest.blank(source)));
    }
}
