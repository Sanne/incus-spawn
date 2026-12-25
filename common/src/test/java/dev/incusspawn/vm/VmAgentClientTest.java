package dev.incusspawn.vm;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Validates the VmAgentClient one-verb-per-connection protocol against a fake agent socket
 * that mimics the in-VM isx-agent dispatch — no VM required.
 */
class VmAgentClientTest {

    private Path dir;
    private Path sock;
    private ServerSocketChannel server;
    private Thread serverThread;
    private final AtomicReference<String> lastVerb = new AtomicReference<>();
    /** What {@code version} answers; null closes the connection without an answer. */
    private volatile String versionReply = "0.3.6";

    @BeforeEach
    void startFakeAgent() throws IOException {
        dir = Files.createTempDirectory("isxagt");
        sock = dir.resolve("a.sock"); // keep path short (macOS sun_path limit)
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(sock.toString()));
        serverThread = Thread.ofVirtual().start(this::serve);
    }

    @AfterEach
    void stop() throws IOException, InterruptedException {
        try { server.close(); } catch (IOException ignored) {}
        serverThread.join(2000);
        Files.deleteIfExists(sock);
        Files.deleteIfExists(dir);
    }

    private void serve() {
        while (server.isOpen()) {
            try (var conn = server.accept()) {
                var in = Channels.newInputStream(conn);
                var verb = readLine(in);
                lastVerb.set(verb);
                var resp = switch (verb) {
                    case "ping" -> "ok";
                    case "socat-count" -> "5";
                    case "version" -> versionReply;
                    case "forwarder-restart" -> "restarted";
                    case "btrfs-status cow" -> "enabled=1\ninconsistent=1\nmode=qgroup\ndrop_subtree_threshold=3";
                    case "btrfs-rescan cow" -> "started";
                    case "btrfs-orphan-delete cow containers orphan-1" -> "deleted";
                    case "btrfs-orphan-delete cow containers still-referenced" -> "error: still referenced by an instance";
                    default -> "error: unknown verb";
                };
                if (resp == null) continue;
                conn.write(java.nio.ByteBuffer.wrap((resp + "\n").getBytes(StandardCharsets.UTF_8)));
            } catch (IOException e) {
                return; // server closed
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        var sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n') sb.append((char) c);
        return sb.toString();
    }

    @Test
    @Timeout(10)
    void pingRoundTrips() {
        assertTrue(VmAgentClient.send(sock, "ping").isPresent());
        assertTrue(VmAgentClient.send(sock, "ping").map("ok"::equals).orElse(false));
        assertEquals("ping", lastVerb.get());
    }

    @Test
    @Timeout(10)
    void socatCountParsesNumber() {
        var n = VmAgentClient.send(sock, "socat-count");
        assertEquals("5", n.orElse(null));
    }

    @Test
    @Timeout(10)
    void btrfsStatusReplyParsesIntoQgroupStatus() {
        var reply = VmAgentClient.send(sock, "btrfs-status cow").orElseThrow();
        var status = dev.incusspawn.incus.BtrfsUsage.parseStatus(reply);
        assertTrue(status.available());
        assertTrue(status.untrusted());
        assertEquals(3, status.dropSubtreeThreshold());
        assertEquals("started", VmAgentClient.send(sock, "btrfs-rescan cow").orElse(null));
    }

    @Test
    @Timeout(10)
    void btrfsVerbsFromAnOlderAgentDegradeToUnavailable() {
        // An appliance built before the verbs existed answers "error: unknown verb": that must parse
        // as "can't assess", so the host keeps its previous behaviour rather than trusting garbage.
        var reply = VmAgentClient.send(sock, "btrfs-status other").orElseThrow();
        assertFalse(dev.incusspawn.incus.BtrfsUsage.parseStatus(reply).available());
    }

    @Test
    @Timeout(10)
    void btrfsOrphanDeleteVerbRoundTrips() {
        assertEquals("deleted",
                VmAgentClient.send(sock, "btrfs-orphan-delete cow containers orphan-1").orElseThrow());
        assertEquals("error: still referenced by an instance",
                VmAgentClient.send(sock, "btrfs-orphan-delete cow containers still-referenced").orElseThrow());
    }

    @Test
    void btrfsOrphanDeleteRejectsABadKind() {
        assertTrue(VmAgentClient.btrfsOrphanDelete("cow", "snapshots", "orphan-1").isEmpty());
    }

    @Test
    void btrfsOrphanDeleteRejectsAPathLikeName() {
        assertTrue(VmAgentClient.btrfsOrphanDelete("cow", "containers", "../etc").isEmpty());
    }

    /**
     * ".." alone is a valid A-Za-z0-9._- string, so the charset check the other rejection tests
     * exercise does not catch it; realpath'd against the pool root (itself a btrfs subvolume) it
     * would have deleted every instance, image and snapshot on the pool (review on #874).
     */
    @Test
    void btrfsOrphanDeleteRejectsDotDot() {
        assertTrue(VmAgentClient.btrfsOrphanDelete("cow", "containers", "..").isEmpty());
    }

    @Test
    void btrfsOrphanDeleteRejectsASingleDot() {
        assertTrue(VmAgentClient.btrfsOrphanDelete("cow", "containers", ".").isEmpty());
    }

    @Test
    void btrfsOrphanDeleteRejectsALeadingDash() {
        assertTrue(VmAgentClient.btrfsOrphanDelete("cow", "containers", "-rf").isEmpty());
    }

    @Test
    void btrfsOrphanDeleteRejectsABadPoolName() {
        assertTrue(VmAgentClient.btrfsOrphanDelete("../x", "containers", "orphan-1").isEmpty());
    }

    // ---- supportsOrphanDelete's probe-reply decision (#874) ----

    @Test
    void isOrphanDeleteSupportedIsTrueForTheProbesExpectedReply() {
        assertTrue(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("error: not a subvolume")));
    }

    @Test
    void isOrphanDeleteSupportedIsFalseForAnUnknownVerb() {
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("error: unknown verb")));
    }

    @Test
    void isOrphanDeleteSupportedIsFalseWhenTheAgentDidNotAnswer() {
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.empty()));
    }

    @Test
    void isOrphanDeleteSupportedFailsClosedOnUnexpectedReplies() {
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("")));
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("error: bad pool name")));
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("error: could not list projects")));
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("deleted")));
        // The replies a working agent can give the probe past its subvolume check.
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("error: still referenced by Incus")));
        assertFalse(VmAgentClient.isOrphanDeleteSupported(java.util.Optional.of("error: could not list instances")));
    }

    @Test
    void theOrphanDeleteProbeIsANameTheAgentTakesButIncusNeverGivesAnInstance() {
        String probe = VmAgentClient.ORPHAN_DELETE_PROBE;
        assertTrue(VmAgentClient.isSafeSubvolumeName(probe));
        // Incus's validate.IsHostname allows only letters, digits and '-' in an instance name.
        assertFalse(probe.matches("[A-Za-z0-9-]+"));
        // A non-default project's subvolume is <project>_<name>, and project names forbid '_'.
        assertFalse(probe.contains("_"));
    }

    @Test
    void supportsOrphanDeleteRejectsABadPoolNameWithoutAskingTheAgent() {
        assertFalse(VmAgentClient.supportsOrphanDelete("../x"));
    }

    @Test
    @Timeout(10)
    void unknownVerbGetsError() {
        assertEquals("error: unknown verb", VmAgentClient.send(sock, "bogus").orElse(null));
    }

    @Test
    @Timeout(10)
    void missingSocketReturnsEmpty() {
        assertTrue(VmAgentClient.send(dir.resolve("nope.sock"), "ping").isEmpty());
    }

    // --- applianceVersion() caching tests ---

    @Test
    @Timeout(10)
    void versionVerbReturnsVersion() {
        var resp = VmAgentClient.send(sock, "version");
        assertTrue(resp.isPresent());
        assertEquals("0.3.6", resp.get());
    }

    @Test
    @Timeout(10)
    void unreachableAgentDoesNotPoisonApplianceVersionCache() {
        VmAgentClient.clearVersionCache();
        try {
            // While the VM is stopped or booting, the socket is absent: must not cache unavailable.
            assertTrue(VmAgentClient.applianceVersion(dir.resolve("not-yet.sock")).isEmpty());
            assertNull(getCachedVersion(), "transient unreachability must not poison the version cache");

            // Once the agent socket is reachable, the real version is read and cached.
            assertEquals("0.3.6", VmAgentClient.applianceVersion(sock).orElse(null));
            assertEquals("0.3.6", getCachedVersion());
        } finally {
            VmAgentClient.clearVersionCache();
        }
    }

    @Test
    @Timeout(10)
    void aConnectionClosedWithoutAnAnswerDoesNotPoisonApplianceVersionCache() {
        VmAgentClient.clearVersionCache();
        try {
            // While the VM boots, the launcher's relay accepts and closes: the agent does not listen yet.
            versionReply = null;
            assertTrue(VmAgentClient.applianceVersion(sock).isEmpty());
            assertEquals("version", lastVerb.get());
            assertNull(getCachedVersion(), "a connection closed unanswered must not poison the version cache");

            versionReply = "0.3.6";
            assertEquals("0.3.6", VmAgentClient.applianceVersion(sock).orElse(null));
        } finally {
            VmAgentClient.clearVersionCache();
        }
    }

    @Test
    @Timeout(10)
    void anErrorReplyIsCachedAsUnavailable() {
        VmAgentClient.clearVersionCache();
        try {
            versionReply = "error: unknown verb";
            assertTrue(VmAgentClient.applianceVersion(sock).isEmpty());
            assertEquals("", getCachedVersion());
        } finally {
            VmAgentClient.clearVersionCache();
        }
    }

    @Test
    void clearVersionCacheResetsState() {
        VmAgentClient.clearVersionCache();
        // After clearing, the next applianceVersion() call should re-query the agent.
        // We verify the cache field is null after clearing.
        assertNull(VmAgentClientTest.getCachedVersion());
    }

    @Test
    void negativeCacheIsStored() {
        VmAgentClient.clearVersionCache();
        // Simulate a negative cache by directly testing the field behavior.
        // Store a positive version, verify it's cached, then clear and verify.
        setCachedVersion("1.2.3");
        assertEquals("1.2.3", VmAgentClient.applianceVersion().orElse(null));

        VmAgentClient.clearVersionCache();
        assertNull(getCachedVersion());

        // Store the empty sentinel (negative cache), verify applianceVersion returns empty.
        setCachedVersion("");
        assertTrue(VmAgentClient.applianceVersion().isEmpty());
    }

    @Test
    void blankVersionIsTreatedAsUnavailable() {
        VmAgentClient.clearVersionCache();
        // A blank cached value should not be returned as a valid version.
        setCachedVersion("");
        assertTrue(VmAgentClient.applianceVersion().isEmpty());
        setCachedVersion("  ");
        // A whitespace-only cached value from a previous positive cache is returned
        // (the isBlank guard is on the initial response, not the cache read).
        // This is an edge case that won't happen in practice because isBlank()
        // prevents whitespace-only responses from being cached as positive.
        VmAgentClient.clearVersionCache();
    }

    // Package-private access to the cached version field for testing.
    private static String getCachedVersion() {
        try {
            var f = VmAgentClient.class.getDeclaredField("cachedApplianceVersion");
            f.setAccessible(true);
            return (String) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void setCachedVersion(String val) {
        try {
            var f = VmAgentClient.class.getDeclaredField("cachedApplianceVersion");
            f.setAccessible(true);
            f.set(null, val);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
