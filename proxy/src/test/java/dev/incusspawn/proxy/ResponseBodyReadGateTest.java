package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A test reads a response's body where the response arrives: in a step nested in the one that sends the
 * request, or with the whole chain on the client's context (#3537).
 * Chained from the test's thread, the read is attached by that thread, and a response that came first has
 * already lost its body for want of a handler, so the test sees an empty one (design/testing.md
 * "Reading a response's body where it arrives").
 */
class ResponseBodyReadGateTest {

    private static final Path TESTS = Path.of("src/test/java");
    private static final Pattern COMPOSE = Pattern.compile("\\.\\s*(?:compose|flatMap)\\s*(?=\\()");
    private static final Pattern SENDS = Pattern.compile("\\.\\s*send\\s*(?=\\()|::\\s*send\\b");
    /** A step chained after the one that sends, whichever method takes it. */
    private static final Pattern NEXT = Pattern.compile("\\s*\\.\\s*\\w+\\s*(?=\\()");
    private static final Pattern READS = Pattern.compile("(?:\\.|::)\\s*(?:body|handler|bodyHandler|endHandler|pipeTo)\\b");
    /** What runs the chain it is given on the client's context. */
    private static final Pattern ON_CONTEXT = Pattern.compile("\\b(?:runOnContext|onClient|onClientContext)\\s*$");
    private static final Pattern COMMENT_OR_STRING = Pattern.compile(
            "//[^\\n]*|/\\*(?s:.*?)\\*/|\"\"\"(?s:.*?)\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"|'(?:[^'\\\\\\n]|\\\\.)+'");

    @Test
    void everyBodyIsReadWhereTheResponseArrives() throws IOException {
        var offenders = new StringBuilder();
        try (var files = Files.walk(TESTS)) {
            for (var file : files.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                for (var line : offenders(Files.readString(file))) {
                    offenders.append(file).append(':').append(line).append('\n');
                }
            }
        }
        assertEquals("", offenders.toString(),
                "nest the read in the step that sends, .compose(req -> req.send().compose(resp -> resp.body())),"
                        + " or the body may arrive before the test's thread asks for it");
    }

    @Test
    void theGateTellsAReadAttachedByTheTestsThreadFromOneOnTheEventLoop() {
        assertEquals(List.of(2), offenders("client.request(o)\n.compose(req -> req.send())\n.compose(resp -> resp.body());"));
        assertEquals(List.of(1), offenders("client.request(o).compose(HttpClientRequest::send).compose(HttpClientResponse::body);"));
        assertEquals(List.of(1), offenders("client.request(o).compose(r -> r.send(\")\")).onSuccess(resp -> resp.handler(h));"));
        assertEquals(List.of(1), offenders("client.request(o).compose(req -> req.send()).onComplete(ar -> ar.result().body());"));
        assertEquals(List.of(1), offenders("client.request(o).flatMap(req -> req.send()).flatMap(resp -> resp.body());"));
        assertEquals(List.of(1), offenders("client.request(o).compose(req -> req.send()).expecting(ok).compose(resp -> resp.body());"),
                "a step between the send and the read");
        assertEquals(List.of(1), offenders("client.request(o).compose(req -> req.send(sent.body())).compose(resp -> resp.body());"),
                "a body() in what is sent is not the response's");

        assertEquals(List.of(), offenders("client.request(o).compose(req -> req.send().compose(resp -> resp.body()));"));
        assertEquals(List.of(), offenders("client.request(o).compose(req -> req.send().compose(resp -> resp.body())).map(a -> a.body());"),
                "the response was read where it arrived, so the later body() is another object's");
        assertEquals(List.of(), offenders("context.runOnContext(v -> client.request(o).compose(req -> req.send())"
                + ".compose(resp -> resp.body()).onComplete(result));"));
        assertEquals(List.of(), offenders("client.request(o).compose(HttpClientRequest::send).map(HttpClientResponse::statusCode);"));
    }

    /** The 1-based lines of {@code source} whose send is followed by a read chained from the caller's thread. */
    static List<Integer> offenders(String source) {
        var code = COMMENT_OR_STRING.matcher(source).replaceAll(m -> m.group().replaceAll("[^\\n]", " "));
        var found = new ArrayList<Integer>();
        var compose = COMPOSE.matcher(code);
        while (compose.find()) {
            int end = close(code, compose.end());
            var sends = SENDS.matcher(code).region(compose.end(), end);
            // A step that also reads what it sent hands on no response, so a later body() is not one's
            if (sends.find() && !READS.matcher(code).region(afterSend(code, sends.end()), end).find()
                    && readsLater(code, end) && !onContext(code, compose.start())) {
                found.add(1 + (int) code.substring(0, compose.start()).chars().filter(c -> c == '\n').count());
            }
        }
        return found;
    }

    /** The offset past the send's own arguments, whose body() is the request's. */
    private static int afterSend(String code, int at) {
        return code.charAt(at) == '(' ? close(code, at) : at;
    }

    /** Whether a step of the chain that goes on at {@code from} reads a body in its argument. */
    private static boolean readsLater(String code, int from) {
        var next = NEXT.matcher(code);
        while (next.region(from, code.length()).lookingAt()) {
            from = close(code, next.end());
            if (READS.matcher(code).region(next.end(), from).find()) return true;
        }
        return false;
    }

    /** Whether a call that runs its argument on the client's context encloses {@code at}. */
    private static boolean onContext(String code, int at) {
        int depth = 0;
        for (int i = at - 1; i >= 0; i--) {
            char c = code.charAt(i);
            if (c == ')') depth++;
            else if (c == '(' && --depth < 0) {
                if (ON_CONTEXT.matcher(code.substring(0, i)).find()) return true;
                depth = 0;
            }
        }
        return false;
    }

    /** The offset just past the parenthesis that closes the one at {@code open}. */
    private static int close(String code, int open) {
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i + 1;
        }
        return code.length();
    }
}
