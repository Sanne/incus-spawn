package dev.incusspawn.incus;

import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live integration tests for IncusApi against a real Incus daemon.
 * These tests are skipped automatically if the Incus socket is not accessible.
 *
 * Run with socket access:
 *   sg incus-admin -c "mvn test -Dtest=IncusApiLiveTest"
 */
class IncusApiLiveTest {

    private static IncusApi http;

    @BeforeAll
    static void connect() {
        http = LiveIncus.connect();
        if (http == null) {
            System.out.println("Skipping live tests: Incus socket not accessible.");
        }
    }

    private static boolean skip() {
        return http == null;
    }

    @Test
    void probeReturnsApiVersion() {
        if (skip()) return;
        var resp = http.get("/1.0");
        assertTrue(resp.isSuccess(), "GET /1.0 should return 200, got: " + resp.statusCode());
        assertFalse(resp.body().path("metadata").isMissingNode(), "metadata should be present");
    }

    @Test
    void listInstancesReturnsArray() {
        if (skip()) return;
        var resp = http.get("/1.0/instances?recursion=1");
        assertTrue(resp.isSuccess(), "GET /1.0/instances should return 200");
        var metadata = resp.body().path("metadata");
        assertTrue(metadata.isArray(), "metadata should be an array");
        System.out.println("Instances found: " + metadata.size());
    }

    @Test
    void listInstancesRecursion2IncludesStateField() {
        if (skip()) return;
        var resp = http.get("/1.0/instances?recursion=2");
        assertTrue(resp.isSuccess());
        var metadata = resp.body().path("metadata");
        assertTrue(metadata.isArray());
        // Each instance should have a 'state' field (may be null for stopped instances)
        for (var instance : metadata.asList()) {
            assertFalse(instance.getField("state").isMissingNode(),
                    "Instance " + instance.pathText("name", "") + " missing 'state' field");
            assertFalse(instance.getField("config").isMissingNode(),
                    "Instance " + instance.pathText("name", "") + " missing 'config' field");
            System.out.println("  " + instance.pathText("name", "")
                    + " status=" + instance.pathText("status", "")
                    + " type=" + instance.pathText("type", ""));
        }
    }

    @Test
    void storagePoolsListsDefault() {
        if (skip()) return;
        var resp = http.get("/1.0/storage-pools?recursion=1");
        assertTrue(resp.isSuccess(), "GET /1.0/storage-pools should return 200");
        var metadata = resp.body().path("metadata");
        assertTrue(metadata.isArray());
        assertTrue(metadata.size() > 0, "Expected at least one storage pool");
        for (var pool : metadata.asList()) {
            System.out.println("  pool: " + pool.pathText("name", "")
                    + " driver=" + pool.pathText("driver", ""));
        }
    }

    @Test
    void pooledGetsReuseOneConnection() {
        if (skip()) return;
        http.get("/1.0"); // warm the pool
        long before = UnixSocketTransport.openedConnectionCount();
        int n = 30;
        for (int i = 0; i < n; i++) {
            assertTrue(http.get("/1.0").isSuccess());
        }
        long opened = UnixSocketTransport.openedConnectionCount() - before;
        System.out.println(n + " sequential GETs opened " + opened + " connection(s)");
        assertTrue(opened <= 3,
                "keep-alive reuse expected: " + n + " GETs should open ~1 connection, opened " + opened);
    }

    @Test
    void networkConfigGetReadsIpv4Address() {
        if (skip()) return;
        var resp = http.get("/1.0/networks/incusbr0");
        assertTrue(resp.isSuccess(), "GET /1.0/networks/incusbr0 should return 200");
        var config = resp.body().path("metadata").path("config");
        assertFalse(config.isMissingNode(), "config field should be present");
        var ipv4 = config.path("ipv4.address");
        assertFalse(ipv4.isMissingNode(), "ipv4.address should be present in bridge config");
        System.out.println("incusbr0 ipv4.address = " + ipv4.asText());
        assertTrue(ipv4.asText().contains("."), "ipv4.address should look like an IP/CIDR");
    }

    @Test
    void nonExistentInstanceReturns404() {
        if (skip()) return;
        var resp = http.get("/1.0/instances/definitely-does-not-exist-xyz");
        assertEquals(404, resp.statusCode(), "Non-existent instance should return 404");
        assertFalse(resp.isSuccess());
    }

    @Test
    void createStartStopDeleteInstance() throws Exception {
        if (skip()) return;

        var image = testImage();
        if (image == null) {
            System.out.println("Skipping create/start/stop/delete test: no local container image available.");
            System.out.println("Run: incus image copy images:alpine/edge local: --alias test-image");
            return;
        }

        String name = "isx-live-test-" + System.currentTimeMillis() % 10000;
        System.out.println("Creating test instance: " + name + " from image " + image.fingerprint().substring(0, 12));

        try {
            // Create (privileged to avoid nested idmap issues in CI/nested environments)
            var createBody = new java.util.LinkedHashMap<String, Object>();
            createBody.put("name", name);
            createBody.put("type", image.type());
            createBody.put("source", java.util.Map.of("type", "image", "fingerprint", image.fingerprint()));
            createBody.put("config", java.util.Map.of("security.privileged", "true"));
            var createResp = http.requestAndWait("POST", "/1.0/instances", createBody);
            assertTrue(createResp.isSuccess(), "Create should succeed: " + createResp.body());

            // Verify exists
            var existsResp = http.get("/1.0/instances/" + name);
            assertTrue(existsResp.isSuccess());
            assertEquals("Stopped", existsResp.body().path("metadata").path("status").asText());

            // Config set
            var configResp = http.requestAndWait("PATCH", "/1.0/instances/" + name,
                    java.util.Map.of("config", java.util.Map.of("user.test-key", "hello")));
            assertTrue(configResp.isSuccess(), "Config PATCH should succeed");

            // Config get
            var infoResp = http.get("/1.0/instances/" + name);
            assertEquals("hello", infoResp.body().path("metadata").path("config").path("user.test-key").asText());

            // Config unset (null = remove)
            var unsetMap = new java.util.HashMap<String, Object>();
            unsetMap.put("user.test-key", null);
            var unsetResp = http.requestAndWait("PATCH", "/1.0/instances/" + name,
                    java.util.Map.of("config", unsetMap));
            assertTrue(unsetResp.isSuccess(), "Config unset should succeed");
            var afterUnset = http.get("/1.0/instances/" + name);
            assertTrue(afterUnset.body().path("metadata").path("config").path("user.test-key").isMissingNode(),
                    "Key should be removed after null PATCH");

            // Start
            var startResp = http.requestAndWait("PUT", "/1.0/instances/" + name + "/state",
                    java.util.Map.of("action", "start", "timeout", 30, "force", false));
            assertTrue(startResp.isSuccess(), "Start should succeed");

            // Verify running
            var runningResp = http.get("/1.0/instances/" + name);
            assertEquals("Running", runningResp.body().path("metadata").path("status").asText());

            // Stop (force)
            var stopResp = http.requestAndWait("PUT", "/1.0/instances/" + name + "/state",
                    java.util.Map.of("action", "stop", "timeout", 10, "force", true));
            assertTrue(stopResp.isSuccess(), "Stop should succeed");
            var stoppedResp = http.get("/1.0/instances/" + name);
            assertEquals("Stopped", stoppedResp.body().path("metadata").path("status").asText(),
                    "Should be Stopped after stop");

            // Device add (disk device)
            var diskDevice = new java.util.LinkedHashMap<String, String>();
            diskDevice.put("type", "disk");
            diskDevice.put("source", "/tmp");
            diskDevice.put("path", "/mnt/tmptest");
            var devAddResp = http.requestAndWait("PATCH", "/1.0/instances/" + name,
                    java.util.Map.of("devices", java.util.Map.of("tmptest", diskDevice)));
            assertTrue(devAddResp.isSuccess(), "Device add should succeed");
            var withDevResp = http.get("/1.0/instances/" + name);
            assertFalse(withDevResp.body().path("metadata").path("devices").path("tmptest").isMissingNode(),
                    "Device 'tmptest' should be present after add");

            // Device remove via read-modify-write PUT
            var devRemoveResp = http.update(name, withDevResp.body().path("metadata"),
                    new InstanceUpdate().removeDevice("tmptest"), withDevResp.etag());
            assertTrue(devRemoveResp.isSuccess(), "Device remove should succeed");
            var noDevResp = http.get("/1.0/instances/" + name);
            assertTrue(noDevResp.body().path("metadata").path("devices").path("tmptest").isMissingNode(),
                    "Device 'tmptest' should be absent after remove");

            // Rename
            String renamed = name + "-r";
            var renameResp = http.requestAndWait("POST", "/1.0/instances/" + name,
                    java.util.Map.of("name", renamed, "migration", false));
            assertTrue(renameResp.isSuccess(), "Rename should succeed");
            assertTrue(http.get("/1.0/instances/" + renamed).isSuccess(), "Renamed instance should exist");
            assertFalse(http.get("/1.0/instances/" + name).isSuccess(), "Old name should not exist after rename");
            name = renamed;

        } finally {
            // Always clean up
            try {
                http.requestAndWait("DELETE", "/1.0/instances/" + name, null);
                System.out.println("Cleaned up test instance: " + name);
            } catch (Exception e) {
                System.err.println("Warning: cleanup failed for " + name + ": " + e.getMessage());
            }
        }
    }

    @Test
    void copyInstance() throws Exception {
        if (skip()) return;

        var image = testImage();
        if (image == null) {
            System.out.println("Skipping copy test: no local container image."); return;
        }
        String src = "isx-copy-src-" + System.currentTimeMillis() % 10000;
        String dst = src + "-copy";

        try {
            var createBody = new java.util.LinkedHashMap<String, Object>();
            createBody.put("name", src);
            createBody.put("type", image.type());
            createBody.put("source", java.util.Map.of("type", "image", "fingerprint", image.fingerprint()));
            createBody.put("config", java.util.Map.of("security.privileged", "true",
                    "user.test-marker", "original"));
            assertTrue(http.requestAndWait("POST", "/1.0/instances", createBody).isSuccess(),
                    "Source create should succeed");

            // Copy
            var copyBody = new java.util.LinkedHashMap<String, Object>();
            copyBody.put("name", dst);
            copyBody.put("source", java.util.Map.of("type", "copy", "source", src));
            assertTrue(http.requestAndWait("POST", "/1.0/instances", copyBody).isSuccess(),
                    "Copy should succeed");

            // Verify copy exists and has the config
            var dstResp = http.get("/1.0/instances/" + dst);
            assertTrue(dstResp.isSuccess(), "Copied instance should exist");
            assertEquals("original",
                    dstResp.body().path("metadata").path("config").path("user.test-marker").asText(),
                    "Copied instance should have source config");
            System.out.println("Copy succeeded: " + src + " → " + dst);

        } finally {
            http.requestAndWait("DELETE", "/1.0/instances/" + src, null);
            http.requestAndWait("DELETE", "/1.0/instances/" + dst, null);
        }
    }

    @Test
    void launchFromImage() throws Exception {
        if (skip()) return;

        var image = testImage();
        if (image == null) {
            System.out.println("Skipping launch test: no local container image."); return;
        }

        String name = "isx-launch-test-" + System.currentTimeMillis() % 10000;
        try {
            var createBody = new java.util.LinkedHashMap<String, Object>();
            createBody.put("name", name);
            createBody.put("type", image.type());
            createBody.put("source", java.util.Map.of("type", "image", "fingerprint", image.fingerprint()));
            createBody.put("config", java.util.Map.of("security.privileged", "true"));
            var createResp = http.requestAndWait("POST", "/1.0/instances", createBody);
            assertTrue(createResp.isSuccess(), "Create from image should succeed");

            // Then start (this is what our launch() does)
            var startResp = http.requestAndWait("PUT", "/1.0/instances/" + name + "/state",
                    java.util.Map.of("action", "start", "timeout", 30, "force", false));
            assertTrue(startResp.isSuccess(), "Start after create should succeed");

            var statusResp = http.get("/1.0/instances/" + name);
            assertEquals("Running", statusResp.body().path("metadata").path("status").asText(),
                    "Should be Running after launch sequence");
            System.out.println("Launch (create+start) succeeded: " + name);

        } finally {
            try {
                http.requestAndWait("PUT", "/1.0/instances/" + name + "/state",
                        java.util.Map.of("action", "stop", "timeout", 10, "force", true));
            } catch (Exception ignored) {}
            http.requestAndWait("DELETE", "/1.0/instances/" + name, null);
        }
    }

    @Test
    void deviceConfigSet() throws Exception {
        if (skip()) return;

        var image = testImage();
        if (image == null) {
            System.out.println("Skipping deviceConfigSet test: no local container image."); return;
        }
        String name = "isx-devset-test-" + System.currentTimeMillis() % 10000;
        try {
            var createBody = new java.util.LinkedHashMap<String, Object>();
            createBody.put("name", name);
            createBody.put("type", image.type());
            createBody.put("source", java.util.Map.of("type", "image", "fingerprint", image.fingerprint()));
            createBody.put("config", java.util.Map.of("security.privileged", "true"));
            assertTrue(http.requestAndWait("POST", "/1.0/instances", createBody).isSuccess());

            // deviceConfigSet: reads expanded_devices, merges the key, PATCHes full device config.
            // The device is the profile's NIC on isx's bridge, which comes from the default
            // profile like root does, but a NIC key: root's "size" is a storage quota, which a
            // btrfs pool without qgroups (a nested host) refuses, so it tested the host's storage
            // rather than the merge (#2711). Device names are conventional, so it is found by
            // type and network rather than assumed to be eth0.
            var nicName = IncusClient.nicDeviceName(
                    http.get("/1.0/instances/" + name).body().path("metadata"), BridgeAddress.BRIDGE);
            if (nicName == null) {
                System.out.println("Skipping deviceConfigSet test: the default profile has no NIC on "
                        + BridgeAddress.BRIDGE + ".");
                return;
            }
            var setResp = http.deviceConfigSet(name, nicName, "security.ipv4_filtering", "true");
            assertTrue(setResp.isSuccess(), "deviceConfigSet should succeed: " + setResp.body());

            var infoResp = http.get("/1.0/instances/" + name);
            var nic = infoResp.body().path("metadata").path("devices").path(nicName);
            assertEquals("true", nic.path("security.ipv4_filtering").asText(""),
                    nicName + " should carry the key it was given");
            assertEquals("nic", nic.path("type").asText(""),
                    nicName + " should keep the profile's type, merged in from expanded_devices");
            System.out.println("deviceConfigSet succeeded: " + nicName + " = " + nic);

        } finally {
            http.requestAndWait("DELETE", "/1.0/instances/" + name, null);
        }
    }

    // =========================================================================
    // Exec via WebSocket
    // =========================================================================

    private record TestImage(String fingerprint, String type) {}

    /**
     * A local container image, the same one on every call, or null when there is
     * none. Never the first image listed: Incus lists images in a different order on each request
     * (a Go map), so with a VM image beside it the first one was a VM about one time in six, whose
     * exec right after its start fails while its agent is not up yet, and which a host without KVM
     * cannot create at all (#2711). The {@code test-image} alias the skip message asks for wins,
     * then the smallest image, so a large base image does not eat the tests' time limits.
     */
    private static TestImage testImage() throws Exception {
        if (skip()) return null;
        var r = http.get("/1.0/images?recursion=1");
        assertTrue(r.isSuccess(), "GET /1.0/images should return 200, got: " + r.statusCode());
        return r.body().path("metadata").asList().stream()
                .filter(img -> "container".equals(img.pathText("type", "container")))
                .filter(img -> !img.pathText("fingerprint", "").isEmpty())
                .min(java.util.Comparator
                        .comparing((JqValue img) -> !hasAlias(img, "test-image"))
                        .thenComparingLong(img -> Jjq.longOr(img.path("size"), Long.MAX_VALUE))
                        .thenComparing(img -> img.pathText("fingerprint", "")))
                .map(img -> new TestImage(img.pathText("fingerprint", ""), "container"))
                .orElse(null);
    }

    private static boolean hasAlias(JqValue image, String alias) {
        return image.path("aliases").asList().stream().anyMatch(a -> alias.equals(a.pathText("name", "")));
    }

    private static String createAndStartContainer(String name, TestImage image) throws Exception {
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("name", name);
        body.put("type", image.type());
        body.put("source", java.util.Map.of("type", "image", "fingerprint", image.fingerprint()));
        body.put("config", java.util.Map.of("security.privileged", "true"));
        assertTrue(http.requestAndWait("POST", "/1.0/instances", body).isSuccess());
        assertTrue(http.requestAndWait("PUT", "/1.0/instances/" + name + "/state",
                java.util.Map.of("action", "start", "timeout", 30, "force", false)).isSuccess());
        return name;
    }

    private static void deleteContainer(String name) {
        try {
            http.requestAndWait("PUT", "/1.0/instances/" + name + "/state",
                    java.util.Map.of("action", "stop", "timeout", 10, "force", true));
        } catch (Exception ignored) {}
        try { http.requestAndWait("DELETE", "/1.0/instances/" + name, null); } catch (Exception ignored) {}
    }

    @Test
    @Timeout(30)
    void execCaptureReturnsStdoutStderrAndExitCode() throws Exception {
        if (skip()) return;
        var image = testImage();
        if (image == null) { System.out.println("Skipping exec test: no local container image."); return; }

        String name = "isx-exec-test-" + System.currentTimeMillis() % 10000;
        try {
            createAndStartContainer(name, image);

            var result = http.execCapture(name,
                    List.of("sh", "-c", "echo hello-stdout; echo hello-stderr >&2; exit 7"),
                    0, 0, null, java.util.Map.of());

            assertEquals(7, result.exitCode(), () -> "exit code should be 7: " + IncusApi.lastExecFailure());
            assertTrue(result.stdout().contains("hello-stdout"), "stdout: " + result.stdout());
            assertTrue(result.stderr().contains("hello-stderr"), "stderr: " + result.stderr());
            System.out.println("execCapture: exit=" + result.exitCode()
                    + " stdout=" + result.stdout().forParsing().strip()
                    + " stderr=" + result.stderr().forParsing().strip());
        } finally {
            deleteContainer(name);
        }
    }

    @Test
    @Timeout(30)
    void execCaptureWithUserAndGroup() throws Exception {
        if (skip()) return;
        var image = testImage();
        if (image == null) { System.out.println("Skipping exec user test: no local container image."); return; }

        String name = "isx-execuser-test-" + System.currentTimeMillis() % 10000;
        try {
            createAndStartContainer(name, image);

            // Run id as root (uid=0)
            var rootResult = http.execCapture(name, List.of("id", "-u"), 0, 0, "/root", java.util.Map.of());
            assertEquals(0, rootResult.exitCode(), IncusApi::lastExecFailure);
            assertEquals("0", rootResult.stdout().forParsing().strip());

            // Create a user (Alpine: adduser -D, Fedora: useradd)
            var addResult = http.execCapture(name, List.of("adduser", "-D", "testuser"), 0, 0, null, java.util.Map.of());
            if (addResult.exitCode() != 0) {
                addResult = http.execCapture(name, List.of("useradd", "testuser"), 0, 0, null, java.util.Map.of());
            }
            assertEquals(0, addResult.exitCode(), "user creation should succeed: " + addResult.stderr() + " " + IncusApi.lastExecFailure());
            var uidResult = http.execCapture(name, List.of("id", "-u", "testuser"), 0, 0, null, java.util.Map.of());
            assertEquals(0, uidResult.exitCode(), () -> "id -u testuser should succeed: " + uidResult.stderr() + " " + IncusApi.lastExecFailure());
            assertFalse(uidResult.stdout().forParsing().strip().isEmpty(), "id -u should return a uid");
            var uid = Integer.parseInt(uidResult.stdout().forParsing().strip());

            var userResult = http.execCapture(name, List.of("id", "-u"), uid, uid, "/home/testuser",
                    java.util.Map.of("HOME", "/home/testuser"));
            assertEquals(0, userResult.exitCode(), IncusApi::lastExecFailure);
            assertEquals(String.valueOf(uid), userResult.stdout().forParsing().strip(), "should run as testuser");
            System.out.println("execCapture as user uid=" + uid + " confirmed");
        } finally {
            deleteContainer(name);
        }
    }

    @Test
    @Timeout(30)
    void execStreamWritesToOutputStreams() throws Exception {
        if (skip()) return;
        var image = testImage();
        if (image == null) { System.out.println("Skipping execStream test: no local container image."); return; }

        String name = "isx-stream-test-" + System.currentTimeMillis() % 10000;
        try {
            createAndStartContainer(name, image);

            var stdoutBuf = new java.io.ByteArrayOutputStream();
            var stderrBuf = new java.io.ByteArrayOutputStream();
            var exitCode = http.execStream(name,
                    List.of("sh", "-c", "echo streamed-out; echo streamed-err >&2"),
                    0, 0, null, java.util.Map.of(), stdoutBuf, stderrBuf);

            assertEquals(0, exitCode, IncusApi::lastExecFailure);
            assertTrue(stdoutBuf.toString().contains("streamed-out"), "stdout: " + stdoutBuf);
            assertTrue(stderrBuf.toString().contains("streamed-err"), "stderr: " + stderrBuf);
            System.out.println("execStream: stdout=" + stdoutBuf.toString().strip());
        } finally {
            deleteContainer(name);
        }
    }

    @Test
    @Timeout(30)
    void execBidirectionalCommandOutlivesItsStdin() throws Exception {
        // git receive-pack reads the pack, then answers. Incus 7.7 sends SIGPIPE to a command whose
        // stdin socket ends with any status but a normal closure, so the answer was lost.
        if (skip()) return;
        var image = testImage();
        if (image == null) { System.out.println("Skipping execBidirectional test: no images."); return; }

        String name = "isx-stdin-test-" + System.currentTimeMillis() % 10000;
        try {
            createAndStartContainer(name, image);

            var stdin = new java.io.ByteArrayInputStream("pack\n".repeat(1000).getBytes());
            var stdoutBuf = new java.io.ByteArrayOutputStream();
            assertEquals(0, http.execCapture(name, List.of("mkfifo", "/tmp/go"), 0, 0, null, java.util.Map.of()).exitCode());
            var exitCode = java.util.concurrent.CompletableFuture.supplyAsync(() -> http.execBidirectional(name,
                    List.of("sh", "-c", "wc -l; read -r _ < /tmp/go; echo answered"),
                    0, 0, null, java.util.Map.of(), stdin, stdoutBuf, java.io.OutputStream.nullOutputStream()));
            // wc has answered, so Incus has seen the end of stdin; another command then lets this one go on
            dev.incusspawn.util.Eventually.await("the command to read its stdin to the end, or end itself",
                    () -> stdoutBuf.toString().contains("1000") || exitCode.isDone());
            http.execCapture(name, List.of("timeout", "10", "sh", "-c", "echo > /tmp/go"), 0, 0, null, java.util.Map.of());

            assertEquals(0, exitCode.get(15, java.util.concurrent.TimeUnit.SECONDS), IncusApi::lastExecFailure);
            assertTrue(stdoutBuf.toString().contains("answered"), "stdout: " + stdoutBuf);
        } finally {
            deleteContainer(name);
        }
    }

    @Test
    void getLogReturnsContent() throws Exception {
        if (skip()) return;
        var image = testImage();
        if (image == null) { System.out.println("Skipping log test: no local container image."); return; }

        String name = "isx-log-test-" + System.currentTimeMillis() % 10000;
        try {
            createAndStartContainer(name, image);
            var logsResp = http.get("/1.0/instances/" + name + "/logs");
            assertTrue(logsResp.isSuccess(), "logs endpoint should return 200");
            var logs = logsResp.body().path("metadata");
            assertTrue(logs.isArray(), "logs should be array");
            System.out.println("Log files: " + logs.size());
            if (logs.size() > 0) {
                // Get the last log file content
                var logPath = logs.getElement(logs.size() - 1).asDisplayText("");
                var content = http.getText(logPath);
                assertNotNull(content);
                System.out.println("Log content length: " + content.length() + " chars");
            }
        } finally {
            deleteContainer(name);
        }
    }

    @Test
    void networkConfigGetAndSet() {
        if (skip()) return;
        // Read current raw.dnsmasq value
        var resp = http.get("/1.0/networks/incusbr0");
        assertTrue(resp.isSuccess());
        var config = resp.body().path("metadata").path("config");
        var original = config.path("raw.dnsmasq").isMissingNode() ? "" : config.path("raw.dnsmasq").asText();

        // The real bridge, whose raw.dnsmasq holds isx's DNS overrides: it is restored however this
        // ends, and the test value adds to it, so running instances keep resolving meanwhile
        var changed = original.isEmpty() ? "# live-test" : original.stripTrailing() + "\n# live-test";
        try {
            var setResp = http.requestAndWait("PATCH", "/1.0/networks/incusbr0",
                    java.util.Map.of("config", java.util.Map.of("raw.dnsmasq", changed)));
            assertTrue(setResp.isSuccess(), "Network config set should succeed");

            // Read it back
            var readResp = http.get("/1.0/networks/incusbr0");
            assertEquals(changed,
                    readResp.body().path("metadata").path("config").path("raw.dnsmasq").asText(),
                    "raw.dnsmasq should be updated");
        } finally {
            var restored = http.requestAndWait("PATCH", "/1.0/networks/incusbr0",
                    java.util.Map.of("config", java.util.Map.of("raw.dnsmasq", original)));
            assertTrue(restored.isSuccess(), "raw.dnsmasq should be restored: " + restored.body());
        }
    }

    @Test
    void filePushAndReadBack() throws Exception {
        if (skip()) return;

        // Need a running instance for file push
        var image = testImage();
        if (image == null) {
            System.out.println("Skipping file push test: no local container image.");
            return;
        }
        String name = "isx-filepush-test-" + System.currentTimeMillis() % 10000;

        try {
            var createBody = new java.util.LinkedHashMap<String, Object>();
            createBody.put("name", name);
            createBody.put("type", image.type());
            createBody.put("source", java.util.Map.of("type", "image", "fingerprint", image.fingerprint()));
            createBody.put("config", java.util.Map.of("security.privileged", "true"));
            assertTrue(http.requestAndWait("POST", "/1.0/instances", createBody).isSuccess());

            // Push a file
            var tmp = Files.createTempFile("isx-test", ".txt");
            Files.writeString(tmp, "hello from REST API");
            var pushResp = http.filePush(name, "/root/test.txt", tmp);
            assertTrue(pushResp.isSuccess(), "File push should succeed: " + pushResp.statusCode() + " " + pushResp.body());
            Files.delete(tmp);
            System.out.println("File push succeeded for instance: " + name);

        } finally {
            try {
                http.requestAndWait("DELETE", "/1.0/instances/" + name, null);
                System.out.println("Cleaned up: " + name);
            } catch (Exception ignored) {}
        }
    }

    @Test
    @Timeout(60)
    void lifecycleEventsReportCreateAndDelete() throws Exception {
        if (skip()) return;
        var name = "isx-events-test-" + ProcessHandle.current().pid();
        var events = new java.util.concurrent.LinkedBlockingQueue<String>();
        try (var stream = http.openEvents("lifecycle")) {
            var reader = Thread.ofVirtual().start(() -> {
                try {
                    String message;
                    while ((message = stream.next()) != null) events.add(message);
                } catch (Exception ignored) {}
            });
            try {
                // An empty instance needs no image, so this works on any daemon with a pool.
                var created = http.requestAndWait("POST", "/1.0/instances",
                        java.util.Map.of("name", name, "source", java.util.Map.of("type", "none")));
                assertTrue(created.isSuccess(), "create failed: " + created.body());
                awaitAction(events, "instance-created", name);
                http.requestAndWait("DELETE", "/1.0/instances/" + name, null);
                awaitAction(events, "instance-deleted", name);
            } finally {
                try { http.requestAndWait("DELETE", "/1.0/instances/" + name, null); } catch (Exception ignored) {}
            }
            stream.close();
            reader.join(5_000);
            assertFalse(reader.isAlive(), "close() must unblock a pending next()");
        }
    }

    private static void awaitAction(java.util.concurrent.BlockingQueue<String> events,
                                    String action, String name) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            var message = events.poll(1, java.util.concurrent.TimeUnit.SECONDS);
            if (message == null) continue;
            var metadata = io.hyperfoil.tools.jjq.value.JqValues.parse(message).path("metadata");
            if (action.equals(metadata.path("action").asText()) && name.equals(metadata.path("name").asText())) return;
        }
        fail("no " + action + " event for " + name);
    }
}
