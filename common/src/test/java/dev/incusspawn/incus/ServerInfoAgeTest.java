package dev.incusspawn.incus;

import dev.incusspawn.Environment;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The {@code /1.0} answer read on connecting is reused by its age, so an upgraded Incus is seen (#3632). */
class ServerInfoAgeTest {

    private static final String NEW_FEATURE = "added_by_the_upgrade";

    private final FakeIncusDaemon daemon = new FakeIncusDaemon().apiExtensions("storage");
    private final AtomicLong now = new AtomicLong(1_000_000);

    /** Connected as {@link IncusApi#tryConnect()} connects: the probe's {@code /1.0} answer comes with it. */
    private IncusApi connect() throws Exception {
        var probed = daemon.requestPooled("GET", "/1.0", null, Map.of(), new byte[0], 3);
        return new IncusApi(daemon, probed, now::get);
    }

    @Test
    void anAnswerReadOnConnectingIsReusedOnlyWhileItIsRecent() throws Exception {
        var api = connect();
        var client = new IncusClient(api);
        var requests = daemon.requests().size();
        daemon.apiExtensions("storage", NEW_FEATURE);

        now.addAndGet(IncusApi.SERVER_INFO_MAX_AGE_NANOS - 1);
        assertFalse(client.hasApiExtension(NEW_FEATURE));
        assertEquals(requests, daemon.requests().size(), "a command's first question costs no request");

        now.incrementAndGet();
        assertTrue(client.hasApiExtension(NEW_FEATURE), "the age counts from the connect, not from the first question");
    }

    @Test
    void anAnswerAskedAfreshReplacesTheOneFromConnecting() throws Exception {
        var api = connect();
        var client = new IncusClient(api);
        daemon.apiExtensions("storage", NEW_FEATURE);

        api.serverInfoFresh();
        assertTrue(client.hasApiExtension(NEW_FEATURE));
        now.addAndGet(IncusApi.SERVER_INFO_MAX_AGE_NANOS);
        assertTrue(client.hasApiExtension(NEW_FEATURE), "the answer from connecting never comes back");
    }

    @Test
    void theVersionShownForAConnectionCostsNoRequestHoweverOldItsAnswer() throws Exception {
        var api = connect();
        var requests = daemon.requests().size();

        now.addAndGet(2 * IncusApi.SERVER_INFO_MAX_AGE_NANOS);
        assertNotNull(IncusClient.metadataOf(api));
        assertEquals(requests, daemon.requests().size(), "the TUI's About dialog reads it on the UI thread");
    }

    @Test
    void aVersionAskedForWhileIncusWasDownIsReadOnceItAnswers() throws Exception {
        assumeTrue("unknown".equals(Environment.incusServer()), "an Incus runs here");

        var answer = "{\"metadata\":{\"environment\":{\"server_version\":\"7.0\"}}}".getBytes(StandardCharsets.UTF_8);
        try {
            IncusClient.rememberConnected(new IncusApi(daemon, new IncusTransport.RawResponse(200, answer), now::get));
            assertEquals("7.0", Environment.incusServer(), "a TUI opened before Incus was up shows its version");
        } finally {
            // Kept for the process: no other test may read this daemon's version
            IncusClient.rememberConnected(null);
            IncusClient.cachedDaemonMetadata = null;
        }
    }
}
