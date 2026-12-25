package dev.incusspawn.lifecycle;

import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.Platform;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.BridgeRead;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.ResourceLimits;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.CertificateAuthority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * Pins how many Incus API round trips the flows behind {@code isx shell}, {@code isx branch}
 * and the TUI's start action cost. Each round trip is under a millisecond for a read and
 * about ten for a settings write, on Linux and over the macOS vsock tunnel alike (docs/dev/PERFORMANCE-NOTES.md
 * "CLI latency on macOS"), and they are paid in sequence before the user gets a prompt -- so a refactor that turns one GET into four is a latency regression even though
 * every functional test still passes.
 *
 * <p>Budgets are exact, so they ratchet: above budget is a regression to fix; below budget is
 * an improvement, so lower the number here in the same change.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class InstanceLifecycleRequestBudgetTest {

    private static final String NAME = "dev-1";

    private static Map<String, String> stableProofConfig() {
        var config = new java.util.LinkedHashMap<String, String>();
        dev.incusspawn.proxy.InstanceSecret.stampInto(config);
        return config;
    }
    /** A key a caller stamps on its branch; any key works. */
    private static final String OWNER = Metadata.PREFIX + "owner";

    // The bridge subnet conflict diagnostic is only displayed in tmux's status-right on Linux (#1202).
    private static final int BRIDGE_LOOKUP = Platform.isLinux() && System.getenv("TMUX") != null ? 1 : 0;

    private static void assertBudget(int expected, FakeIncusDaemon daemon, String flow) {
        var requests = daemon.requests();
        assertEquals(expected, requests.size(), () -> flow + " should make " + expected
                + " Incus request(s), made " + requests.size() + ":\n  "
                + String.join("\n  ", requests)
                + "\nMore is a latency regression; fewer is an improvement -- lower the budget.");
    }

    @Test
    void startCostsOneStateChangeAndItsWait() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.startInstance(daemon.client(), InstanceName.of(NAME));
        assertBudget(2, daemon, "startInstance");
    }

    @Test
    void aStartForUseAddsOneWriteForItsSecret() {
        // The prep's read, the secret's hash (#934), the start and its wait; the secret itself
        // rides in the readiness probe, which costs nothing it did not cost before.
        var daemon = new FakeIncusDaemon().container(NAME, stableProofConfig()).ipFiltering(NAME, "true");
        assertThrows(IncusException.class, () -> InstanceLifecycle.startForUse(
                daemon.clientWithShortReadyWait(), InstanceName.of(NAME), dev.incusspawn.incus.MachineType.CONTAINER, RecordingOutput.QUIET));
        var requests = daemon.requests();
        var beforeProbe = requests.subList(0, requests.indexOf("POST /1.0/instances/" + NAME + "/exec"));
        assertEquals(List.of("GET /1.0/instances/" + NAME, "PATCH /1.0/instances/" + NAME,
                "PUT /1.0/instances/" + NAME + "/state"), beforeProbe.subList(0, 3), String.join("\n", requests));
        assertEquals(4, beforeProbe.size(), () -> "startForUse before its first probe:\n" + String.join("\n", requests)
                + "\nMore is a latency regression; fewer is an improvement -- lower the budget.");
    }

    @Test
    void aVmStartedForUseLosesSecureBootInTheSecretsWrite() {
        // A VM branched before #1238 still has Secure Boot on: turning it off rides in the write
        // the secret makes anyway, so its start costs what a VM already without it costs
        var before = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped",
                Map.of("security.secureboot", "true"));
        var after = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped",
                Map.of("security.secureboot", "false"));
        for (var daemon : List.of(before, after)) {
            assertThrows(IncusException.class, () -> InstanceLifecycle.startForUse(
                    daemon.clientWithShortReadyWait(), InstanceName.of(NAME), dev.incusspawn.incus.MachineType.VM, RecordingOutput.QUIET));
        }
        var probe = "POST /1.0/instances/" + NAME + "/exec";
        var beforeRequests = before.requests().subList(0, before.requests().indexOf(probe));
        assertEquals(after.requests().subList(0, after.requests().indexOf(probe)), beforeRequests);
        assertEquals("false", before.instance(NAME).path("config").path("security.secureboot").asText());
    }

    @Test
    void aContainerBranchedBeforeSwapKeepsItsValuesAtStart() {
        // #3372, Sanne's decision: new instances only. A start does not rewrite an existing
        // container's ceiling or give it swap; docs/dev/MIGRATIONS.md moves one by hand
        var daemon = new FakeIncusDaemon().container(NAME, Map.of("limits.memory", "9GB"));
        assertThrows(IncusException.class, () -> InstanceLifecycle.startForUse(
                daemon.clientWithShortReadyWait(), InstanceName.of(NAME), MachineType.CONTAINER, RecordingOutput.QUIET));
        var config = daemon.instance(NAME).path("config");
        assertEquals("9GB", config.path("limits.memory").asText());
        assertFalse(config.has(ResourceLimits.SWAP_KEY));
    }

    @Test
    void anIncusThatTakesNoSwapSizeStillBranches() {
        // Incus 6.0 (Ubuntu 24.04's) takes only a boolean for limits.memory.swap, and refuses a
        // write holding a size: a branch must not send one
        // A fork of a container that has a swap size must not keep it there either
        var branched = new FakeIncusDaemon().apiExtensions("network_bridge_acl_devices")
                .container(NAME, Map.of(ResourceLimits.SWAP_KEY, "16GiB"));
        InstanceLifecycle.configureBranch(branched.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals("8GiB", branched.instance(NAME).path("config").path("limits.memory").asText());
        assertFalse(branched.instance(NAME).path("config").has(ResourceLimits.SWAP_KEY));

    }

    @Test
    void ensureReadyStartsAStoppedInstanceWithoutReadingItAgain() {
        // The shell path already read the instance to see it is stopped: the start's device
        // repairs and its mcp-caller grant (#1182) take that read
        var daemon = new FakeIncusDaemon().container(NAME, stableProofConfig()).ipFiltering(NAME, "true");
        var instance = daemon.instance(NAME);
        assertThrows(IncusException.class, () -> InstanceLifecycle.ensureReady(daemon.clientWithShortReadyWait(),
                InstanceName.of(NAME), instance, dev.incusspawn.incus.MachineType.CONTAINER, RecordingOutput.QUIET));
        var requests = daemon.requests();
        var beforeProbe = requests.subList(0, requests.indexOf("POST /1.0/instances/" + NAME + "/exec"));
        assertEquals(List.of("PATCH /1.0/instances/" + NAME, "PUT /1.0/instances/" + NAME + "/state"),
                beforeProbe.subList(0, 2), String.join("\n", requests));
        assertEquals(3, beforeProbe.size(), () -> "ensureReady before its first probe:\n" + String.join("\n", requests));
    }

    @Test
    void aContainerStartAndItsCaCheckAddOneWriteForTheBoot() {
        // isx shell's and the TUI's start, then their CA check. The start reads the instance once
        // the guest answers, for the boot Incus recorded, and stamps it (#1024); the CA check
        // reuses that read. So the boot costs one PATCH: 6, where it was 5 before #1024.
        var daemon = new FakeIncusDaemon().container(NAME, stableProofConfig()).ipFiltering(NAME, "true");
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(eq(NAME), any(), any(), anyMap());
        var started = InstanceLifecycle.startForUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);
        CertificateAuthority.fixContainerCaIfNeeded(incus, NAME, started, msg -> {});
        var requests = daemon.requests();
        assertEquals(List.of("GET /1.0/instances/" + NAME, "PATCH /1.0/instances/" + NAME),
                requests.subList(requests.size() - 2, requests.size()),
                () -> "the CA check must not read the instance again:\n" + String.join("\n", requests));
        assertBudget(6, daemon, "startForUse + fixContainerCaIfNeeded (container, guest answering)");
    }

    @Test
    void aContainerStartedForUseIsReadyWithoutAnotherSecret() {
        // isx shell into a stopped container: its CA repair starts it, then ensureReady takes the
        // start's read. That read predates the boot stamp the start wrote, so it used to look
        // like a boot isx did not make: a second secret (PATCH, exec, PATCH) and a zmx remount
        var daemon = new FakeIncusDaemon().container(NAME, stableProofConfig()).ipFiltering(NAME, "true");
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(eq(NAME), any(), any(), anyMap());
        var started = InstanceLifecycle.startForUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);
        var beforeReady = daemon.requests().size();
        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), started, MachineType.CONTAINER, RecordingOutput.QUIET);
        var requests = daemon.requests();
        assertEquals(List.of(), requests.subList(beforeReady, requests.size()),
                () -> "ensureReady after startForUse must ask Incus nothing:\n" + String.join("\n", requests));
        assertTrue(daemon.execs().isEmpty(), () -> "and nothing of the guest: " + daemon.execs());
    }

    @Test
    void anSshInstancesKeyAndHostEntryCostAStartNoRequest() throws Exception {
        // The key rides in the readiness probe and the Host entry is a local file (#1640): an
        // SSH-capable start asks Incus exactly what any other start asks
        SshOnStartTest.givenManagedKey();
        var requests = new java.util.ArrayList<List<String>>();
        for (var ssh : List.of(false, true)) {
            var config = stableProofConfig();
            config.put(Metadata.STATIC_IP, "10.166.11.42");
            if (ssh) config.put(Metadata.SSH_SETUP, "true");
            var daemon = new FakeIncusDaemon().container(NAME, config).ipFiltering(NAME, "true");
            var incus = spy(daemon.client());
            doReturn("").when(incus).waitForReady(eq(NAME), any(), any(), anyMap());
            InstanceLifecycle.startForUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);
            requests.add(daemon.requests());
        }
        assertEquals(requests.get(0), requests.get(1));
        assertTrue(java.nio.file.Files.readString(dev.incusspawn.Environment.sshConfigFile()).contains("Host " + NAME));
    }

    @Test
    void aTuiRestartReusesItsListingWithoutAnotherMetadataReadBeforeRestart() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", stableProofConfig());
        var listed = daemon.instance(NAME);
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(eq(NAME), any(), any(), anyMap());
        InstanceLifecycle.restartForUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, false, listed, RecordingOutput.QUIET);
        assertEquals("PATCH /1.0/instances/" + NAME, daemon.requests().getFirst());
        assertBudget(5, daemon, "TUI restart with its listing and guest answering");
    }

    @Test
    void aBranchsCaCheckReusesTheReadThatRecordsItsBoot() {
        // After the branch's start: the read that finds its boot and the stamp (#1024), then the
        // CA check with nothing of its own. resolv.conf already ran inside setupRuntime's single
        // batched exec using the gateway prefetched before the start, so no second exec follows.
        var daemon = new FakeIncusDaemon().container("dev-0", Map.of(Metadata.PROFILE, "tpl-dev"));
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), org.mockito.ArgumentMatchers.any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        // A non-airgapped branch checks the host's proxy first; this host may not run one.
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        try {
            var preflight = BranchFlow.preflight(incus, request, Map.of());
            BranchFlow.create(incus, preflight);
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }

        var requests = daemon.requests();
        var afterStart = requests.subList(requests.indexOf("PUT /1.0/instances/" + NAME + "/state") + 2, requests.size());
        assertEquals(List.of("GET /1.0/instances/" + NAME, "PATCH /1.0/instances/" + NAME), afterStart,
                () -> "the CA check must not read the instance again and resolv.conf runs inside setupRuntime:\n"
                        + String.join("\n", requests));
    }

    @Test
    void aBranchReadsItsCopyOnceBeforeItStarts(@TempDir Path shared) {
        // configureBranch's read, which integration with the host takes too: it read the copy
        // again for its host resources, host repositories and build source
        var resources = HostResourceSetup.serialize(List.of(
                new ImageDef.HostResource(shared.toString(), "/home/agentuser/shared", "readonly")));
        var daemon = new FakeIncusDaemon().container("dev-0",
                Map.of(Metadata.PROFILE, "tpl-dev", Metadata.HOST_RESOURCES, resources));
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), org.mockito.ArgumentMatchers.any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        try {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }

        // Between the copy and the start: configureBranch's one read, reused by the start's
        // prefetch after overlaying the branch's config writes. The copy holds no device for the
        // resource, so none is removed, which would read the copy again
        var requests = daemon.requests();
        var beforeStart = requests.subList(requests.indexOf("POST /1.0/instances"),
                requests.indexOf("PUT /1.0/instances/" + NAME + "/state"));
        assertEquals(1, beforeStart.stream().filter(("GET /1.0/instances/" + NAME)::equals).count(),
                () -> String.join("\n", requests));
        // and the host resource that read holds is still applied from it, in the one write
        assertEquals(1, beforeStart.stream().filter(("PATCH /1.0/instances/" + NAME)::equals).count(),
                () -> String.join("\n", requests));
        assertTrue(hasDiskFrom(daemon.instance(NAME), shared), () -> daemon.instance(NAME).path("devices").toString());
    }

    @Test
    void aBranchWithHostResourcesAnInboxAndKvmWritesItsSettingsOnce(@TempDir Path dir) throws Exception {
        // Each was a settings write of its own after the branch's one, about 10 ms each before
        // the start (#3375)
        var shared = Files.createDirectory(dir.resolve("shared"));
        var inbox = Files.createDirectory(dir.resolve("inbox"));
        var resources = HostResourceSetup.serialize(List.of(
                new ImageDef.HostResource(shared.toString(), "/home/agentuser/shared", "readonly")));
        var daemon = new FakeIncusDaemon().container("dev-0",
                Map.of(Metadata.PROFILE, "tpl-dev", Metadata.HOST_RESOURCES, resources));
        var request = new BranchFlow.Request("dev-0", NAME, false, true, NetworkMode.FULL,
                inbox, null, null, null, List.of(), false, Map.of());
        var original = BranchFlow.proxyHealthCheck;
        var exists = BranchFlow.hostPathExists;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        BranchFlow.hostPathExists = path -> true;
        try {
            BranchFlow.create(daemon.client(), BranchFlow.preflight(daemon.client(), request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
            BranchFlow.hostPathExists = exists;
        }

        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon),
                () -> String.join("\n", daemon.requests()));
        var after = daemon.instance(NAME);
        assertTrue(hasDiskFrom(after, shared), () -> after.path("devices").toString());
        assertTrue(hasDiskFrom(after, inbox), () -> after.path("devices").toString());
        assertEquals("/dev/kvm", after.path("devices").path("kvm").path("source").asText(), () -> after.path("devices").toString());
    }

    @Test
    void aBranchReadsTheBridgeOnceAndAsksTheProxyOnce() throws Exception {
        // The proxy's health check, its drift check, the subnet check and the branch's
        // configuration each read the bridge (a proxy-only branch's ACL a fifth time), and the
        // drift check asked /health again, where one of each answers them all. So did the account
        // refresh, with an Incus client of its own (#3373). The health check is the real one,
        // against a proxy answering on the bridge's address.
        var daemon = new FakeIncusDaemon().container("dev-0", Map.of(Metadata.PROFILE, "tpl-dev"))
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"));
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), org.mockito.ArgumentMatchers.any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        try (var health = dev.incusspawn.proxy.HealthEndpoint.reportingPid(ProcessHandle.current().pid())) {
            var signalled = new java.util.ArrayList<Long>();
            var sender = dev.incusspawn.proxy.ProxyService.replaceAccountRefreshSender(signalled::add);
            try {
                BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
            } finally {
                dev.incusspawn.proxy.ProxyService.replaceAccountRefreshSender(sender);
            }
            assertEquals(1, health.asked(), "the drift check and the account refresh take the health check's own answer");
            // The account refresh signals the PID the health check was told, with no client, bridge read or /health of its own
            assertEquals(List.of(ProcessHandle.current().pid()), signalled);
        }

        var bridgeReads = daemon.requests().stream().filter("GET /1.0/networks/incusbr0"::equals).count();
        assertEquals(1, bridgeReads, () -> String.join("\n", daemon.requests()));
    }

    @Test
    void aContainerBranchUpToItsStartWithTheProxysOwnHealthCheck() throws Exception {
        // Every request of a container branch from its preflight to its start, with the real
        // health check against a proxy answering on the bridge's address: the other branch budgets
        // replace the check, so a request it or its drift check adds would pass them. After the
        // start, aBranchsCaCheckReusesTheReadThatRecordsItsBoot pins the rest.
        var daemon = new FakeIncusDaemon().container("dev-0", Map.of(Metadata.PROFILE, "tpl-dev"))
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"));
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), org.mockito.ArgumentMatchers.any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        try (var health = dev.incusspawn.proxy.HealthEndpoint.serve()) {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
            assertEquals(1, health.asked(), "the drift check judges the health check's own answer");
        }

        var instance = "/1.0/instances/" + NAME;
        var bridge = "GET /1.0/networks/incusbr0";
        var requests = daemon.requests();
        var throughStart = requests.subList(0, requests.indexOf("PUT " + instance + "/state") + 2);
        // The source and the free name, the pool's free space, the bridge (the health check's on
        // Linux, which every later step takes), the pools for the copy, the copy and its wait,
        // the new machine-id, configureBranch's read, the addresses taken, the .network file and
        // the one write (reused by the start's prefetch), then the start and its wait
        var expected = List.of(
                "GET /1.0/instances/dev-0", "GET " + instance,
                "GET /1.0/storage-pools/default/resources", bridge, "GET /1.0/storage-pools?recursion=1",
                "POST /1.0/instances", "GET /1.0/operations/op-1/wait?timeout=120",
                "POST " + instance + "/files?path=%2Fetc%2Fmachine-id",
                "GET " + instance, "GET /1.0/instances?recursion=1",
                "POST " + instance + "/files?path=%2Fetc%2Fsystemd%2Fnetwork%2F10-eth0.network",
                "PATCH " + instance,
                "PUT " + instance + "/state", "GET /1.0/operations/op-2/wait?timeout=120");
        java.util.function.Supplier<String> listed = () -> "a branch through its start:\n  "
                + String.join("\n  ", requests)
                + "\nMore is a latency regression; fewer is an improvement -- lower the budget.";
        if (Platform.isLinux()) {
            assertEquals(expected, throughStart, listed);
        } else {
            // macOS asks the proxy on loopback, so the branch's configuration reads the bridge first
            assertEquals(expected.stream().filter(r -> !r.equals(bridge)).toList(),
                    throughStart.stream().filter(r -> !r.equals(bridge)).toList(), listed);
            assertEquals(1, throughStart.stream().filter(bridge::equals).count(), listed);
        }
    }

    @Test
    void aVmBranchAfterItsAgentAnswers() {
        // #1238 saw about 2.3 s from the agent answering to the branch being ready. Everything after
        // the readiness wait: the .network file pushed for the MAC Incus gave the NIC at the start,
        // and the single batched setupRuntime exec (which carries the secret, network check and
        // resolv.conf fix). Each exec is its POST, a WebSocket per fd and the wait for its exit code.
        // The CA check reads nothing of its own, so 9 where it was 15 (and 17 before).
        var daemon = new FakeIncusDaemon()
                .instance("dev-0", "virtual-machine", "Stopped", Map.of(Metadata.PROFILE, "tpl-dev",
                        "volatile.eth0.hwaddr", "00:16:3e:12:34:56"))
                .servesExecs();
        var incus = spy(daemon.client());
        doNothing().when(incus).waitForReady(NAME, MachineType.VM);
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        // A non-airgapped branch checks the host's proxy first; this host may not run one.
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        try {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }

        var requests = daemon.requests();
        var afterStart = requests.subList(requests.indexOf("PUT /1.0/instances/" + NAME + "/state") + 2, requests.size());
        assertEquals(List.of(
                        "GET /1.0/instances/" + NAME,
                        "POST /1.0/instances/" + NAME + "/files?path=%2Fetc%2Fsystemd%2Fnetwork%2F10-eth0.network",
                        "POST /1.0/instances/" + NAME + "/exec", "GET /1.0/operations/exec-1/wait?timeout=<bounded>"),
                // The setup exec is bounded: its wait asks for what is left of its limit, rounded down
                afterStart.stream().filter(r -> !r.startsWith("WS "))
                        .map(r -> r.startsWith("GET /1.0/operations/exec-1/wait?timeout=")
                                ? "GET /1.0/operations/exec-1/wait?timeout=<bounded>" : r).toList(),
                () -> String.join("\n", afterStart));
        assertEquals(8, afterStart.size(), () -> "after the VM's agent answers, made " + afterStart.size()
                + ":\n  " + String.join("\n  ", afterStart)
                + "\nMore is a latency regression; fewer is an improvement -- lower the budget.");
    }

    @Test
    void preparingHostDevicesReadsTheInstanceOnce() {
        // Filtering already on, as on every instance branched since #905's check: re-arming it
        // must cost nothing then.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "true");
        InstanceLifecycle.prepareForStart(daemon.client(), InstanceName.of(NAME));
        assertBudget(1, daemon, "prepareForStart");
    }

    @Test
    void startingWithAGoneHostResourceAnEarlierStartRemovedReadsTheInstanceOnce(@TempDir Path dir) {
        // An earlier start removed the device of a host resource no longer on the host: removing it
        // again read the instance a second time to find it absent
        var resources = HostResourceSetup.serialize(List.of(new ImageDef.HostResource(
                dir.resolve("gone").toString(), "/home/agentuser/gone", "readonly")));
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.HOST_RESOURCES, resources))
                .ipFiltering(NAME, "true");
        InstanceLifecycle.prepareForStart(daemon.client(), InstanceName.of(NAME), RecordingOutput.into(new java.util.ArrayList<>()));
        assertBudget(1, daemon, "prepareForStart (a gone host resource whose device is already removed)");
    }

    @Test
    void startingWithTwoGoneHostResourcesRemovesTheirDevicesInOneWrite(@TempDir Path dir) throws Exception {
        // Each removal read and wrote the instance: two gone resources cost two of each
        var first = Files.createDirectory(dir.resolve("first"));
        var second = Files.createDirectory(dir.resolve("second"));
        var resources = List.of(
                new ImageDef.HostResource(first.toString(), "/home/agentuser/first", "readonly"),
                new ImageDef.HostResource(second.toString(), "/home/agentuser/second", "readonly"));
        var daemon = new FakeIncusDaemon().container(NAME,
                        Map.of(Metadata.HOST_RESOURCES, HostResourceSetup.serialize(resources)))
                .ipFiltering(NAME, "true");
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(false, new BranchDevices(true, null, path -> false, null)));
        Files.delete(first);
        Files.delete(second);
        daemon.clearRequests();

        InstanceLifecycle.prepareForStart(daemon.client(), InstanceName.of(NAME), RecordingOutput.into(new java.util.ArrayList<>()));
        // The start's read, then the removal's own read and its write
        assertBudget(3, daemon, "prepareForStart (two gone host resources)");
        assertFalse(daemon.client().instanceMetadata(NAME).path("devices").toString().contains("hr-"),
                () -> daemon.client().instanceMetadata(NAME).path("devices").toString());
    }

    @Test
    void checkingAHealthyStaticIpBeforeStart() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.STATIC_IP, "10.166.11.20"));
        InstanceNetwork.fixStaticIpIfNeeded(daemon.client(), InstanceName.of(NAME));
        assertBudget(2, daemon, "fixStaticIpIfNeeded (IP already on the bridge subnet)");
    }

    @Test
    void prefetchingRuntimeConfig() {
        // One instance read for every config key, plus the bridge lookup.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.WORKDIR, "/home/agentuser/project",
                Metadata.SHELL_COMMAND, "zsh",
                "user.incus-spawn.ssh-setup", "done",
                Metadata.STATIC_IP, "10.166.11.20"));
        var config = RuntimeSetup.prefetchRuntimeConfig(daemon.client(), NAME);
        assertBudget(1 + BRIDGE_LOOKUP, daemon, "prefetchRuntimeConfig");

        assertEquals("/home/agentuser/project", config.workdir());
        // isx mcp answers create_instance from this, rather than reading the instance again.
        assertEquals("10.166.11.20", config.staticIp());
        assertEquals("zsh", config.shellCommand());
        assertEquals("", config.buildSourceJson());
        // And the branch's account reconcile, once it has started.
        assertEquals("10.166.11.20", config.instance().path("config").path(Metadata.STATIC_IP).asText());
        assertTrue(config.hasSshKeys());
    }

    /**
     * Every branch and shell asks whether a baked identity is stale. The stamps and the pins are
     * on the same instance, so that is one read -- it used to be two for any instance with a
     * stamp, which since the no-identity marker includes a template built without a token.
     */
    @Test
    void checkingForAStaleIdentityReadsTheInstanceOnce() {
        var config = new dev.incusspawn.config.SpawnConfig();
        var setups = Map.<String, dev.incusspawn.tool.ToolSetup>of("github", new dev.incusspawn.tool.GhSetup());
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.accountIdentityKey("github"), Metadata.ACCOUNT_IDENTITY_NONE,
                Metadata.accountKey("claude"), "work"));
        var warnings = new java.util.ArrayList<String>();

        InstanceLifecycle.reconcileAccountIdentities(daemon.client(), InstanceName.of(NAME), config, setups,
                Output.diagnosticsTo(warnings::add));

        assertBudget(1, daemon, "reconcileAccountIdentities, nothing stale");
        assertEquals(List.of(), warnings);
        assertTrue(daemon.execs().isEmpty(), "and nothing is asked of the guest");
    }

    /** The shell path hands over the read it made for ensureReady. */
    @Test
    void reconcilingFromTheCallersReadCostsNothing() throws Exception {
        var config = dev.incusspawn.config.Jjq.spawnConfig("github:\n  accounts:\n    me:\n      token: ghp_x\n  default: me\n");
        var gh = new dev.incusspawn.tool.GhSetup();
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.accountIdentityKey("github"), gh.bakedAccountIdentity(config, "me"),
                Metadata.ACCOUNT_IDENTITY_VERIFIED, "true"));
        var instance = daemon.instance(NAME);

        InstanceLifecycle.reconcileAccountIdentities(daemon.client(), InstanceName.of(NAME), instance, config, null,
                RecordingOutput.QUIET);

        assertBudget(0, daemon, "reconcileAccountIdentities from the caller's read");
    }

    @Test
    void anInstanceWithNoStampsIsReadOnce() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.reconcileAccountIdentities(daemon.client(), InstanceName.of(NAME),
                new dev.incusspawn.config.SpawnConfig(),
                Map.of("github", new dev.incusspawn.tool.GhSetup()), RecordingOutput.QUIET);
        assertBudget(1, daemon, "reconcileAccountIdentities, no stamps");
        assertTrue(daemon.execs().isEmpty());
    }

    /**
     * The common case once a token is configured: an instance from a template this isx built,
     * whose identity stamp was checked against the guest at build time. Only an instance whose
     * template an older isx built is asked about its guest, and that once.
     */
    @Test
    void aVerifiedInstanceWithATokenIsReadOnceAndNeverExecs() throws Exception {
        var config = dev.incusspawn.config.Jjq.spawnConfig("github:\n  accounts:\n    me:\n      token: ghp_x\n  default: me\n");
        var gh = new dev.incusspawn.tool.GhSetup();
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.accountIdentityKey("github"), gh.bakedAccountIdentity(config, "me"),
                Metadata.ACCOUNT_IDENTITY_VERIFIED, "true"));
        var warnings = new java.util.ArrayList<String>();

        InstanceLifecycle.reconcileAccountIdentities(daemon.client(), InstanceName.of(NAME), config,
                Map.of("github", gh), Output.diagnosticsTo(warnings::add));

        assertBudget(1, daemon, "reconcileAccountIdentities, verified and current");
        assertEquals(List.of(), warnings);
        assertTrue(daemon.execs().isEmpty());
    }

    @Test
    void preparingAShellReadsTheInstanceOnce() {
        // isx shell, isx run and the TUI's shell: one instance read, plus the bridge lookup.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.WORKDIR, "/home/agentuser/project",
                Metadata.SHELL_COMMAND, "zsh",
                Metadata.PARENT, "dev-0",
                Metadata.PROFILE, "tpl-dev"));
        var prep = IncusClient.ShellPrep.from(daemon.client(), NAME);
        assertBudget(1 + BRIDGE_LOOKUP, daemon, "ShellPrep.from");

        assertEquals("/home/agentuser/project", prep.workdir());
        assertEquals("zsh", prep.shellCommand());
        assertFalse(prep.autoAttachTmux());
        assertEquals("tpl-dev", prep.templateName(), "the leaf template, not the clone it came from");
    }

    @Test
    void prefetchingRuntimeConfigOfAMissingInstanceFails() {
        var daemon = new FakeIncusDaemon();
        assertThrows(IncusException.class,
                () -> RuntimeSetup.prefetchRuntimeConfig(daemon.client(), NAME));
    }

    /**
     * The host's infocmp for a terminal the guest may lack is the setup script's alone, built after
     * the start, so the start goes ahead while it runs (#3381).
     */
    @Test
    void theStartDoesNotWaitForTheHostsTerminfo() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        var stillReading = new java.util.concurrent.CompletableFuture<String>();
        // Bounded: a start that waited for the read would never return, since nothing completes it
        var prefetched = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> RuntimeSetup.prefetchAndStart(
                daemon.client(), InstanceName.of(NAME), dev.incusspawn.incus.MachineType.CONTAINER, null, true, stillReading,
                daemon.instance(NAME)),
                "the start waited for the host's terminfo");
        assertEquals("PUT /1.0/instances/" + NAME + "/state", daemon.requests().get(daemon.requests().size() - 2));

        stillReading.complete("isx-test|terminfo source,");
        assertTrue(RuntimeSetup.buildSetupScript(prefetched, null, dev.incusspawn.config.NetworkMode.FULL, List.of())
                .contains("isx-test|terminfo source,"), "the setup script after the start installs it");
        assertTrue(prefetched.toShellPrep().terminfoHandled());
    }

    @Test
    void branchStartPushesNothingIntoTheStoppedInstance() {
        // Incus stops its forkfile file server on start, and one still finishing a push makes
        // the start wait a full second. The bridge lookup, then the start.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        RuntimeSetup.prefetchAndStart(daemon.client(), InstanceName.of(NAME), dev.incusspawn.incus.MachineType.CONTAINER,
                daemon.instance(NAME));
        assertBudget(2 + BRIDGE_LOOKUP, daemon, "prefetchAndStart");

        var requests = daemon.requests();
        assertTrue(requests.stream().noneMatch(r -> r.contains("/files")),
                () -> "nothing may be pushed between prefetch and start: " + requests);
        assertEquals("PUT /1.0/instances/" + NAME + "/state", requests.get(requests.size() - 2));
    }

    @Test
    void removingGuiFromAnInstanceWithoutGuiOnlyReadsIt() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        GuiPassthrough.removeGui(daemon.client(), NAME);
        assertBudget(1, daemon, "removeGui without GUI state");
    }

    @Test
    void removingGuiStillClearsInheritedGuiState() {
        var daemon = new FakeIncusDaemon()
                .container(NAME, Map.of("environment.WAYLAND_DISPLAY", "/mnt/host-xdg/wayland-0",
                        "environment.GDK_BACKEND", "wayland"))
                .device(NAME, "gpu", Map.of("type", "gpu"));
        var incus = daemon.client();
        GuiPassthrough.removeGui(incus, NAME);

        // Single read + full write (devices + config unsets combined), plus two script pushes.
        assertBudget(4, daemon, "removeGui with GUI state");
        var after = incus.instanceMetadata(NAME);
        assertFalse(after.path("devices").has("gpu"));
        assertFalse(after.path("config").has("environment.WAYLAND_DISPLAY"));
        assertFalse(after.path("config").has("environment.GDK_BACKEND"));
    }

    /** The instance writes (PATCH or PUT) a flow made, whatever it read around them. */
    private static List<String> writes(FakeIncusDaemon daemon) {
        return daemon.requests().stream()
                .filter(r -> r.equals("PATCH /1.0/instances/" + NAME)
                        || r.equals("PUT /1.0/instances/" + NAME))
                .toList();
    }

    private static InstanceLifecycle.BranchSettings branch(NetworkMode mode,
                                                           Map<String, String> accounts) {
        return new InstanceLifecycle.BranchSettings(
                null, "8GiB", "20GiB", mode, "tpl-java", accounts, false);
    }

    @Test
    void configuringABranchIsOneWrite() {
        // #804: this was nine writes, each one an Incus backup-file rewrite. Around the one
        // PATCH: the instance read, one bridge read (gateway, subnet and prefix length together),
        // the listing that finds free addresses, and the push of the static network config.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of("limits.cpu", "4"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertBudget(5, daemon, "configureBranch");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));

        var after = daemon.instance(NAME);
        var config = after.path("config");
        assertFalse(config.has("limits.cpu"), "an unset CPU limit must clear the template's");
        assertEquals("8GiB", config.path("limits.memory").asText());
        assertEquals(ResourceLimits.containerSwapLimit(),
                config.has(ResourceLimits.SWAP_KEY) ? config.path(ResourceLimits.SWAP_KEY).asText() : null,
                "a container may swap up to the host's RAM, and on macOS gets no swap size (#3372)");
        assertEquals(Metadata.TYPE_CLONE, config.path(Metadata.TYPE).asText());
        assertEquals("tpl-java", config.path(Metadata.PARENT).asText());
        assertEquals("10.166.11.2", config.path(Metadata.STATIC_IP).asText());
        assertEquals("10.166.11.1", config.path(Metadata.STATIC_GATEWAY).asText());
        var root = after.path("devices").path("root");
        assertEquals("disk", root.path("type").asText(), "the profile's root disk, overridden whole");
        assertEquals("20GiB", root.path("size").asText());
        var nic = after.path("devices").path("eth0");
        assertEquals("nic", nic.path("type").asText());
        assertEquals("10.166.11.2", nic.path("ipv4.address").asText());
        assertEquals("true", nic.path("security.ipv4_filtering").asText());
    }

    private static InstanceLifecycle.BranchSettings branch(boolean kvm, BranchDevices devices) {
        return new InstanceLifecycle.BranchSettings(null, "8GiB", "20GiB", NetworkMode.FULL, "tpl-java",
                Map.of(), Map.of(), kvm, Map.of(), true, devices);
    }

    @Test
    void aBranchGetsItsHostResourcesInItsOneWrite(@TempDir Path shared) {
        // Each resource was a device write of its own after the branch's one (#3375)
        var resources = HostResourceSetup.serialize(List.of(
                new ImageDef.HostResource(shared.toString(), "/home/agentuser/shared", "readonly")));
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.HOST_RESOURCES, resources));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(false, new BranchDevices(true, null, path -> false, null)));
        assertBudget(5, daemon, "configureBranch (host resources)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        assertTrue(hasDiskFrom(daemon.instance(NAME), shared), () -> daemon.instance(NAME).path("devices").toString());
    }

    /** Whether {@code instance} has a read-only disk device mounting {@code source}. */
    private static boolean hasDiskFrom(JqValue instance, Path source) {
        return instance.path("devices") instanceof io.hyperfoil.tools.jjq.value.JqObject devices
                && devices.values().stream().anyMatch(device -> "disk".equals(device.path("type").asText(""))
                        && source.toString().equals(device.path("source").asText(""))
                        && "true".equals(device.path("readonly").asText("")));
    }

    @Test
    void aBranchGetsItsZmxDeviceInItsOneWrite(@TempDir Path dir) {
        // A read and a write of their own after the branch's one (#3375). Linux only, as
        // ZmxSocketForwardTest: macOS shares no zmx sessions, and the uid is read from /proc
        org.junit.jupiter.api.Assumptions.assumeFalse(Platform.isMacOS(), "host socket sharing is Linux-only");
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.BUILD_SOURCE, "{\"tools\":{\"zmx\":{}}}"));
        var dirs = new ZmxSocketForward.HostDirs(dir.resolve("instances"), dir.resolve("zmx"),
                dev.incusspawn.OwnDirectory::processUid);
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(false, new BranchDevices(true, null, path -> false, dirs)));
        assertBudget(5, daemon, "configureBranch (zmx)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        assertEquals(dirs.instanceDir(NAME).toString(),
                daemon.instance(NAME).path("devices").path(ZmxSocketForward.DEVICE_NAME).path("source").asText());
    }

    @Test
    void aBranchGetsItsInboxInItsOneWrite(@TempDir Path inbox) {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(false, new BranchDevices(false, inbox, path -> false, null)));
        assertBudget(5, daemon, "configureBranch (inbox)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        var device = daemon.instance(NAME).path("devices").path(InstanceLifecycle.INBOX_DEVICE);
        assertEquals(HostResourceSetup.translateForVm(inbox.toString()), device.path("source").asText(), device::toString);
        assertEquals(InstanceLifecycle.INBOX_PATH, device.path("path").asText(), device::toString);
        assertEquals("true", device.path("readonly").asText(), device::toString);
    }

    @Test
    void aBranchGetsKvmInItsOneWrite() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(true, new BranchDevices(false, null, path -> true, null)));
        assertBudget(5, daemon, "configureBranch (KVM)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        var after = daemon.instance(NAME);
        assertEquals("/dev/kvm", after.path("devices").path("kvm").path("source").asText());
        assertEquals("/dev/vhost-vsock", after.path("devices").path("vhost-vsock").path("source").asText());
        assertEquals("true", after.path("config").path(Metadata.KVM_ENABLED).asText());
    }

    @Test
    void aBranchWithEveryDeviceIsStillOneWrite(@TempDir Path dir) throws Exception {
        var shared = Files.createDirectory(dir.resolve("shared"));
        var inbox = Files.createDirectory(dir.resolve("inbox"));
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.HOST_RESOURCES, HostResourceSetup.serialize(List.of(
                        new ImageDef.HostResource(shared.toString(), "/home/agentuser/shared", "readonly"))),
                Metadata.BUILD_SOURCE, "{\"tools\":{\"zmx\":{}}}"));
        var dirs = new ZmxSocketForward.HostDirs(dir.resolve("instances"), dir.resolve("zmx"),
                dev.incusspawn.OwnDirectory::processUid);
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(true, new BranchDevices(true, inbox, path -> true, dirs)));
        assertBudget(5, daemon, "configureBranch (host resources, zmx, inbox and KVM)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        var after = daemon.instance(NAME);
        assertTrue(hasDiskFrom(after, shared), () -> after.path("devices").toString());
        for (var device : List.of(InstanceLifecycle.INBOX_DEVICE, "kvm", "vhost-vsock")) {
            assertTrue(after.path("devices").has(device), () -> device + " in " + after.path("devices"));
        }
        // On macOS, which shares no zmx sessions, the device is withheld, in the same one write
        assertEquals(!Platform.isMacOS(), after.path("devices").has(ZmxSocketForward.DEVICE_NAME),
                () -> after.path("devices").toString());
    }

    @Test
    void aVmBranchGetsFreePageReportingInTheSameWrite() {
        // A VM gets no static network config pushed before start: one request fewer than a
        // container.
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped", Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertBudget(4, daemon, "configureBranch (VM)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        assertEquals(InstanceLifecycle.FREE_PAGE_REPORTING_CONF, daemon.instance(NAME)
                .path("config").path(InstanceLifecycle.RAW_QEMU_CONF).asText());
    }

    @Test
    void aVmBranchBootsWithoutSecureBootInTheSameWrite() {
        // A template built before #1238 still has Secure Boot on; its branches must not pay the
        // SMM firmware's boot time, and must not pay a request for it either
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped", Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertBudget(4, daemon, "configureBranch (VM)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        assertEquals("false", daemon.instance(NAME).path("config").path("security.secureboot").asText());
    }

    @Test
    void aVmBranchGetsNoSwapKey() {
        // A VM's limits.memory is its RAM size; Incus reads limits.memory.swap only for a container
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped", Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertFalse(daemon.instance(NAME).path("config").has(ResourceLimits.SWAP_KEY));
    }

    @Test
    void preparingAVmBuildIsOneReadAndOneWrite() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped", Map.of());
        InstanceLifecycle.prepareVmBuild(daemon.client(), NAME);
        assertBudget(2, daemon, "prepareVmBuild");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        var config = daemon.instance(NAME).path("config");
        assertEquals("false", config.path("security.secureboot").asText());
        assertEquals(ResourceLimits.defaultVmMemoryLimit(), config.path("limits.memory").asText());
        assertEquals(InstanceLifecycle.FREE_PAGE_REPORTING_CONF, config.path(InstanceLifecycle.RAW_QEMU_CONF).asText());
    }

    @Test
    void aVmBuildPutsItsRootOnVirtioBlkInTheSameWrite() {
        // The base VM image's own kernel has no virtio-scsi, Incus's default root bus (#1255)
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped", Map.of());
        InstanceLifecycle.prepareVmBuild(daemon.client(), NAME);
        assertBudget(2, daemon, "prepareVmBuild");
        var root = daemon.instance(NAME).path("devices").path("root");
        assertEquals("virtio-blk", root.path("io.bus").asText(), root.toString());
        assertEquals("/", root.path("path").asText(), "the profile's root device, overridden, not replaced");
        assertEquals("default", root.path("pool").asText());
    }

    @Test
    void preparingAVmBuildKeepsSomeoneElsesRawQemuConf() {
        var custom = "[machine]\nfoo = \"bar\"\n";
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped",
                Map.of(InstanceLifecycle.RAW_QEMU_CONF, custom));
        InstanceLifecycle.prepareVmBuild(daemon.client(), NAME);
        assertEquals(custom, daemon.instance(NAME).path("config").path(InstanceLifecycle.RAW_QEMU_CONF).asText());
        assertEquals("false", daemon.instance(NAME).path("config").path("security.secureboot").asText());
    }

    @Test
    void aContainerBranchGetsNoSecureBootKey() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertFalse(daemon.instance(NAME).path("config").has("security.secureboot"));
    }

    @Test
    void aVmBranchKeepsSomeoneElsesRawQemuConf() {
        var custom = "[machine]\nfoo = \"bar\"\n";
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped",
                Map.of(InstanceLifecycle.RAW_QEMU_CONF, custom));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals(custom, daemon.instance(NAME)
                .path("config").path(InstanceLifecycle.RAW_QEMU_CONF).asText());
    }

    @Test
    void aContainerBranchGetsNoRawQemuConf() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertFalse(daemon.instance(NAME).path("config").has(InstanceLifecycle.RAW_QEMU_CONF));
    }

    @Test
    void droppingInheritedKvmFoldsEverythingIntoOnePut() {
        // PATCH cannot remove a device, so the removal needs a PUT -- which then carries every
        // other change too, rather than adding a PATCH next to it.
        var daemon = new FakeIncusDaemon()
                .container(NAME, Map.of(Metadata.KVM_ENABLED, "true",
                        Metadata.accountKey("github"), "work",
                        Metadata.accountKey("claude"), "personal"))
                .device(NAME, "kvm", Map.of("type", "unix-char", "source", "/dev/kvm"));
        // What BranchFlow.preflight writes before the copy
        ProxyOnlyAcl.write(daemon.client(), "10.166.11.1");
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(NetworkMode.PROXY_ONLY, Map.of("github", "oss")));
        assertEquals(List.of("PUT /1.0/instances/" + NAME), writes(daemon));

        var after = daemon.instance(NAME);
        var config = after.path("config");
        assertFalse(after.path("devices").has("kvm"));
        assertFalse(config.has(Metadata.KVM_ENABLED));
        assertEquals("oss", config.path(Metadata.accountKey("github")).asText());
        assertFalse(config.has(Metadata.accountKey("claude")),
                "a pin the selection does not name is cleared, as AccountSelection.stamp does");
        assertEquals(NetworkMode.PROXY_ONLY.name(), config.path(Metadata.NETWORK_MODE).asText());
        assertEquals("10.166.11.1", config.path(Metadata.PROXY_GATEWAY).asText());
        assertEquals("20GiB", after.path("devices").path("root").path("size").asText());
        assertEquals("10.166.11.2", after.path("devices").path("eth0").path("ipv4.address").asText());
        assertEquals(ProxyOnlyAcl.NAME, after.path("devices").path("eth0").path("security.acls").asText());
    }

    @Test
    void aCopyCarriesItsOwnerFromTheCopyRequestItself() {
        // A caller's metadata is stamped by the copy request, so no extra write and no moment in
        // which the new instance exists without it.
        var daemon = new FakeIncusDaemon().container("tpl-java",
                Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.PROFILE, "tpl-java"));
        daemon.client().copy("tpl-java", NAME,
                new IncusClient.CopyPlan("cow", "btrfs", "cow", true, Map.of()),
                Map.of(OWNER, "someone"));
        assertBudget(2, daemon, "copy (the POST and its operation wait)");

        var config = daemon.instance(NAME).path("config");
        assertEquals("someone", config.path(OWNER).asText());
        assertEquals("tpl-java", config.path(Metadata.PROFILE).asText(),
                "the override is laid over the source's config, not in place of it");
    }

    @Test
    void anEmptyValueInTheCopyRequestRemovesTheSourcesKey() {
        // How BranchFlow drops its source's isx mcp keys from a copy (#1011): no write of its own.
        var daemon = new FakeIncusDaemon().container("mcp-src",
                Map.of(Metadata.MCP_IDEMPOTENCY_KEY, "k1", Metadata.MCP_OWNER, "alice"));
        daemon.client().copy("mcp-src", NAME,
                new IncusClient.CopyPlan("cow", "btrfs", "cow", true, Map.of()),
                Map.of(Metadata.MCP_IDEMPOTENCY_KEY, ""));
        assertBudget(2, daemon, "copy (the POST and its operation wait)");
        var config = daemon.instance(NAME).path("config");
        assertFalse(config.has(Metadata.MCP_IDEMPOTENCY_KEY), config.toString());
        assertEquals("alice", config.path(Metadata.MCP_OWNER).asText());
    }

    @Test
    void extraConfigRidesInTheBranchsOneWrite() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), new InstanceLifecycle.BranchSettings(
                null, "8GiB", "20GiB", NetworkMode.FULL, "tpl-java", Map.of(), Map.of(), false,
                Map.of(OWNER, "someone", Metadata.PREFIX + "note", "x"), true));
        assertBudget(5, daemon, "configureBranch with extra config");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        var config = daemon.instance(NAME).path("config");
        assertEquals("someone", config.path(OWNER).asText());
        assertEquals("x", config.path(Metadata.PREFIX + "note").asText());
    }

    @Test
    void aBranchOfAnAgentsInstanceIsNotTheAgents() {
        // A kept instance still carries the session that created it. A user's branch of it must
        // not inherit that, or the orphan reaper would take it for the dead session's.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.MCP_SESSION, "4242-1700000000000", Metadata.MCP_OWNER, "alice",
                Metadata.MCP_KEPT, "2026-09-27"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        var config = daemon.instance(NAME).path("config");
        assertFalse(config.has(Metadata.MCP_SESSION));
        assertFalse(config.has(Metadata.MCP_OWNER));
        assertFalse(config.has(Metadata.MCP_KEPT));
    }

    @Test
    void noCopyOfACoordinatorMayCallIsxMcp() {
        // #915: only `isx branch --mcp-client` grants it, on the branch it makes; a copy of a
        // coordinator, an agent's fork included, is an ordinary instance.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.MCP_CALLER, "2026-10-05T10:00:00"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));
        assertFalse(daemon.instance(NAME).path("config").has(Metadata.MCP_CALLER));
    }

    @Test
    void aCopyOfAFailedBuildStaysUntrusted() {
        // #936: a branch of foo-failed-build is no less what that build left, so unlike a grant the
        // taint is carried: no host route admits it on the parent's template stamps
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_FAILED_BUILD, Metadata.PROFILE, "tpl-isx-agent"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals(Metadata.TYPE_FAILED_BUILD,
                daemon.instance(NAME).path("config").path(Metadata.UNTRUSTED_LINEAGE).asText());
    }

    @Test
    void anEmptyAccountSelectionKeepsTheCopiedPins() {
        // A caller passing no selection must not wipe what the copy carried.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.accountKey("github"), "work"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals("work", daemon.instance(NAME).path("config")
                .path(Metadata.accountKey("github")).asText());
    }

    /** Every network device Incus would attach at start, whatever it comes from, by name. */
    private static List<String> attachedNics(FakeIncusDaemon daemon) {
        var expanded = daemon.instance(NAME).getField("expanded_devices");
        var nics = new java.util.ArrayList<String>();
        if (expanded instanceof io.hyperfoil.tools.jjq.value.JqObject devices) {
            devices.forEach((name, device) -> {
                if (IncusClient.isNetworkDevice(device)) nics.add(name);
            });
        }
        return nics.stream().sorted().toList();
    }

    @Test
    void theFakeBringsBackAProfileDeviceWhoseOverrideIsRemoved() {
        // #813 went unnoticed because the fake dropped a removed override from expanded_devices
        // instead of letting the profile's device apply again, as Incus does.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of())
                .device(NAME, "eth0", Map.of("type", "nic", "network", "incusbr0", "name", "eth0"));
        daemon.client().deviceRemove(NAME, "eth0");
        assertEquals(List.of("eth0"), attachedNics(daemon));
    }

    @Test
    void anAirgappedBranchHasNoNicInOneWrite() {
        // #813: override-then-remove only dropped the override, and the default profile's eth0
        // came back. A type: none device of the same name is what masks it.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));
        assertBudget(2, daemon, "configureBranch (airgap)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));

        assertEquals(List.of(), attachedNics(daemon));
        var after = daemon.instance(NAME);
        assertEquals("none", after.path("devices").path("eth0").path("type").asText());
        assertEquals(NetworkMode.AIRGAP.name(), after.path("config").path(Metadata.NETWORK_MODE).asText());
    }

    /** The default profile with an InfiniBand device beside its bridge NIC. */
    private static FakeIncusDaemon withProfileInfiniband(FakeIncusDaemon daemon) {
        return daemon.profile("default", Map.of(
                "eth0", Map.of("type", "nic", "network", "incusbr0", "name", "eth0"),
                "ib0", Map.of("type", "infiniband", "nictype", "physical", "parent", "ibp1s0"),
                "root", Map.of("type", "disk", "path", "/", "pool", "default")));
    }

    @Test
    void anAirgappedBranchKeepsNoInfinibandDevice() {
        // #1507: an InfiniBand device reaches a network without any NIC, so airgap masks it too
        var daemon = withProfileInfiniband(new FakeIncusDaemon()).container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));

        assertEquals(List.of(), attachedNics(daemon));
        var after = daemon.instance(NAME);
        assertEquals("none", after.path("devices").path("ib0").path("type").asText());
        assertEquals("eth0,ib0", sortedStamp(after));
    }

    /** The devices airgap stamped as its own masks, sorted. */
    private static String sortedStamp(JqValue instance) {
        return String.join(",", Arrays.stream(
                instance.path("config").path(Metadata.AIRGAP_MASKED).asText().split(",")).sorted().toList());
    }

    /** The default profile with a proxy device beside its bridge NIC, bound as {@code bind}. */
    private static FakeIncusDaemon withProfileProxy(FakeIncusDaemon daemon, String bind) {
        return daemon.profile("default", Map.of(
                "eth0", Map.of("type", "nic", "network", "incusbr0", "name", "eth0"),
                "fwd", Map.of("type", "proxy", "bind", bind,
                        "listen", "tcp:127.0.0.1:8080", "connect", "tcp:192.0.2.1:80"),
                "root", Map.of("type", "disk", "path", "/", "pool", "default")));
    }

    private static String expandedType(FakeIncusDaemon daemon, String device) {
        return daemon.instance(NAME).path("expanded_devices").path(device).path("type").asText();
    }

    @Test
    void anAirgappedBranchMasksAProxyThatBindsInTheInstance() {
        // #1518: it listens in the guest and connects from the host, past every NIC
        var daemon = withProfileProxy(new FakeIncusDaemon(), "instance").container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));

        assertEquals("none", expandedType(daemon, "fwd"));
        assertEquals("eth0,fwd", sortedStamp(daemon.instance(NAME)));
    }

    @Test
    void anAirgappedBranchKeepsAProxyThatBindsOnTheHost() {
        // Only inbound: the host listens and connects into the instance
        var daemon = withProfileProxy(new FakeIncusDaemon(), "host").container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));

        assertEquals("proxy", expandedType(daemon, "fwd"));
        assertEquals("eth0", sortedStamp(daemon.instance(NAME)));
    }

    @Test
    void anAirgappedBranchKeepsAProxyToAHostUnixSocket() {
        // An X11 or audio forward reaches that socket, not a network
        var daemon = new FakeIncusDaemon().profile("default", Map.of(
                "eth0", Map.of("type", "nic", "network", "incusbr0", "name", "eth0"),
                "x11", Map.of("type", "proxy", "bind", "instance",
                        "listen", "unix:@/tmp/.X11-unix/X0", "connect", "unix:@/tmp/.X11-unix/X0"),
                "root", Map.of("type", "disk", "path", "/", "pool", "default"))).container(NAME, Map.of());
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));

        assertEquals("proxy", expandedType(daemon, "x11"));
    }

    @Test
    void branchingWithNetworkFromAnAirgappedInstanceRestoresItsProxy() {
        var daemon = withProfileProxy(new FakeIncusDaemon(), "instance")
                .container(NAME, Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name(),
                        Metadata.AIRGAP_MASKED, "eth0,fwd"))
                .device(NAME, "eth0", Map.of("type", "none"))
                .device(NAME, "fwd", Map.of("type", "none"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));

        var fwd = daemon.instance(NAME).path("expanded_devices").path("fwd");
        assertEquals("proxy", fwd.path("type").asText());
        assertEquals("tcp:192.0.2.1:80", fwd.path("connect").asText());
    }

    /**
     * The start and the steps after it trust the returned config instead of reading the instance:
     * a removed key left in it, such as the source's airgap, would mislead them without an error.
     */
    @Test
    void theConfigureBranchResultHoldsTheConfigIncusThenHolds() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name(), Metadata.MCP_PURPOSE, "the source's"));
        var returned = InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME),
                branch(NetworkMode.FULL, Map.of()), BridgeRead.of(daemon.client()));

        assertFalse(returned.path("config").has(Metadata.NETWORK_MODE), "the source's airgap is gone");
        assertEquals(daemon.instance(NAME).path("config"), returned.path("config"));
    }

    @Test
    void reAirgappingKeepsTheSourcesMasks() {
        // The copy carries the source's masks, which no longer expand to a network device
        var daemon = withProfileInfiniband(new FakeIncusDaemon())
                .container(NAME, Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name(),
                        Metadata.AIRGAP_MASKED, "eth0,ib0"))
                .device(NAME, "eth0", Map.of("type", "none"))
                .device(NAME, "ib0", Map.of("type", "none"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));
        assertBudget(2, daemon, "configureBranch (airgap, from an airgapped instance)");
        assertEquals("eth0,ib0", sortedStamp(daemon.instance(NAME)));
    }

    @Test
    void aBranchWithNetworkKeepsAnInfinibandMaskTheTemplateSetItself() {
        // Only the masks airgap stamped are lifted: the template hid the profile's ib0 itself
        var daemon = withProfileInfiniband(new FakeIncusDaemon())
                .container(NAME, Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name(),
                        Metadata.AIRGAP_MASKED, "eth0"))
                .device(NAME, "eth0", Map.of("type", "none"))
                .device(NAME, "ib0", Map.of("type", "none"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));

        assertEquals(List.of("eth0"), attachedNics(daemon));
        var after = daemon.instance(NAME);
        assertEquals("none", after.path("devices").path("ib0").path("type").asText());
        assertFalse(after.path("config").has(Metadata.AIRGAP_MASKED));
    }

    @Test
    void aBranchWithNetworkFromAnInstanceAirgappedBeforeTheStampRestoresNicsOnly() {
        // Airgap then masked NICs only, so any other mask is the template's own
        var daemon = withProfileInfiniband(new FakeIncusDaemon())
                .container(NAME, Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name()))
                .device(NAME, "eth0", Map.of("type", "none"))
                .device(NAME, "ib0", Map.of("type", "none"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));

        assertEquals(List.of("eth0"), attachedNics(daemon));
        assertEquals("none", daemon.instance(NAME).path("devices").path("ib0").path("type").asText());
    }

    @Test
    void anAirgappedBranchMasksAnInfinibandDeviceOfItsOwn() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of())
                .device(NAME, "ib0", Map.of("type", "infiniband", "nictype", "physical", "parent", "ibp1s0"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));

        assertEquals(List.of(), attachedNics(daemon));
    }

    @Test
    void branchingWithNetworkFromAnAirgappedInstanceRestoresItsInfinibandDevice() {
        var daemon = withProfileInfiniband(new FakeIncusDaemon())
                .container(NAME, Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name(),
                        Metadata.AIRGAP_MASKED, "eth0,ib0"))
                .device(NAME, "eth0", Map.of("type", "none"))
                .device(NAME, "ib0", Map.of("type", "none"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));

        assertEquals(List.of("eth0", "ib0"), attachedNics(daemon));
        var ib = daemon.instance(NAME).path("devices").path("ib0");
        assertEquals("infiniband", ib.path("type").asText());
        assertEquals("ibp1s0", ib.path("parent").asText());
    }

    @Test
    void airgappingACopyOfAClone() {
        // A clone overrides the profile's NIC with its static IP, and carries the address in its
        // metadata: removing that override would bring the profile's NIC back, and the stale
        // address would make the proxy take this instance for its source.
        var daemon = new FakeIncusDaemon()
                .container(NAME, Map.of(Metadata.STATIC_IP, "10.166.11.7",
                        Metadata.STATIC_GATEWAY, "10.166.11.1",
                        Metadata.NETWORK_MODE, NetworkMode.PROXY_ONLY.name(),
                        Metadata.PROXY_GATEWAY, "10.166.11.1"))
                .device(NAME, "eth0", Map.of("type", "nic", "network", "incusbr0", "name", "eth0",
                        "ipv4.address", "10.166.11.7", "security.ipv4_filtering", "true"))
                .device(NAME, "eth1", Map.of("type", "nic", "nictype", "macvlan", "parent", "enp1s0"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.AIRGAP, Map.of()));

        assertEquals(List.of(), attachedNics(daemon));
        var config = daemon.instance(NAME).path("config");
        assertEquals(NetworkMode.AIRGAP.name(), config.path(Metadata.NETWORK_MODE).asText());
        assertFalse(config.has(Metadata.STATIC_IP));
        assertFalse(config.has(Metadata.STATIC_GATEWAY));
        assertFalse(config.has(Metadata.PROXY_GATEWAY));
    }

    @Test
    void branchingWithNetworkFromAnAirgappedInstanceReconnects() {
        // The profile's NIC overwrites the mask in the one write; a mask the template set on a
        // device of its own is not airgap's to lift.
        var daemon = new FakeIncusDaemon()
                .container(NAME, Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name()))
                .device(NAME, "eth0", Map.of("type", "none"))
                .device(NAME, "cache", Map.of("type", "none"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertBudget(6, daemon, "configureBranch (full, from an airgapped instance)");
        assertEquals(List.of("PATCH /1.0/instances/" + NAME), writes(daemon));

        assertEquals(List.of("eth0"), attachedNics(daemon));
        var after = daemon.instance(NAME);
        assertEquals("10.166.11.2", after.path("devices").path("eth0").path("ipv4.address").asText());
        assertEquals("incusbr0", after.path("devices").path("eth0").path("network").asText());
        assertFalse(after.path("config").has(Metadata.NETWORK_MODE),
                "full internet is the absence of a mode, not the airgap the source had");
        assertEquals("none", after.path("devices").path("cache").path("type").asText());
    }

    @Test
    void aFullBranchOfAProxyOnlyInstanceDropsTheMode() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.NETWORK_MODE, NetworkMode.PROXY_ONLY.name(),
                Metadata.PROXY_GATEWAY, "10.166.11.1"));
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        var config = daemon.instance(NAME).path("config");
        assertFalse(config.has(Metadata.NETWORK_MODE));
        assertFalse(config.has(Metadata.PROXY_GATEWAY));
    }

    @Test
    void refusedIpFilteringStillPinsTheAddress() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of())
                .refuseWritesContaining("security.ipv4_filtering");
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        assertEquals(3, writes(daemon).size(),
                "the refused write, one without filtering, then filtering alone, refused again");

        var after = daemon.instance(NAME);
        var nic = after.path("devices").path("eth0");
        assertEquals("10.166.11.2", nic.path("ipv4.address").asText());
        assertFalse(nic.has("security.ipv4_filtering"));
        assertEquals("10.166.11.2", after.path("config").path(Metadata.STATIC_IP).asText());
    }

    @Test
    void aTransientRefusalDoesNotCostIpFiltering() {
        // A first write refused for a reason unrelated to filtering must not leave the branch
        // without spoofing protection: the proxy identifies callers by source address.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).refuseNextWrite();
        InstanceLifecycle.configureBranch(daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of()));
        var nic = daemon.instance(NAME).path("devices").path("eth0");
        assertEquals("10.166.11.2", nic.path("ipv4.address").asText());
        assertEquals("true", nic.path("security.ipv4_filtering").asText());
    }

    @Test
    void anyOtherRefusalFailsTheBranch() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of())
                .refuseWritesContaining("limits.memory");
        assertThrows(IncusException.class, () -> InstanceLifecycle.configureBranch(
                daemon.client(), InstanceName.of(NAME), branch(NetworkMode.FULL, Map.of())));
        assertFalse(daemon.instance(NAME).path("config").has(Metadata.STATIC_IP));
    }

    @Test
    void removingDevicesAnInstanceDoesNotHaveOnlyReadsIt() {
        // KVM passthrough cleared stale KVM devices first; on a template without them that was a
        // full PUT of the instance for nothing.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of());
        daemon.client().devicesRemoveAll(NAME, List.of("kvm", "vhost-vsock"));
        assertBudget(1, daemon, "devicesRemoveAll of absent devices");
    }

    @Test
    void removingADeviceUncontendedIsOneReadAndOneWrite() {
        // The write carries the read's ETag so a concurrent add is not lost (#1234); that
        // costs a second round only when another writer actually got in between.
        var daemon = new FakeIncusDaemon().container(NAME, Map.of())
                .device(NAME, "kvm", Map.of("type", "unix-char", "path", "/dev/kvm"));
        daemon.client().devicesRemoveAll(NAME, List.of("kvm"));
        assertBudget(2, daemon, "devicesRemoveAll of a present device");
    }

    @Test
    void staleSubnetScanCostDoesNotGrowWithInstanceCount() {
        // The bridge lookup and one listing, which already carries every instance's config.
        for (int n : new int[] {1, 10}) {
            var daemon = new FakeIncusDaemon();
            for (int i = 0; i < n; i++) {
                daemon.container("dev-" + i, Map.of(Metadata.STATIC_IP, "10.166.11." + (20 + i)));
            }
            InstanceNetwork.findStaleSubnetInstances(daemon.client());
            assertBudget(2, daemon, "findStaleSubnetInstances with " + n + " instance(s)");
        }
    }

    // The three root execs of a running guest that isx waits on have a time limit: each is still
    // one exec, its POST, a WebSocket per fd and one wait for its exit code, and nothing more.

    /** The requests of one exec in {@code name}: its POST, a WebSocket per fd and its wait. */
    private static void assertOneExec(List<String> requests, String what) {
        assertEquals(1, requests.stream().filter(r -> r.equals("POST /1.0/instances/" + NAME + "/exec")).count(),
                () -> what + ":\n" + String.join("\n", requests));
        assertEquals(4, requests.stream().filter(r -> r.startsWith("WS ")).count(), () -> what + ":\n" + String.join("\n", requests));
        assertEquals(1, requests.stream().filter(r -> r.startsWith("GET /1.0/operations/") && r.contains("/wait")).count(),
                () -> what + ":\n" + String.join("\n", requests));
    }

    @Test
    void aRunningVmsAgentProbeIsOneExec() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running", stableProofConfig()).servesExecs();
        InstanceLifecycle.ensureReady(daemon.client(), InstanceName.of(NAME), daemon.instance(NAME), MachineType.VM, RecordingOutput.FAIL_ON_WARN);
        assertOneExec(daemon.requests(), "the agent probe");
        assertBudget(6, daemon, "ensureReady (running VM holding its secret)");
    }

    @Test
    void aSecretGivenToABootIsxDidNotMakeIsOneExecAndNothingAfterIt() {
        // A container rebooted outside isx: the hash and its boot stamp in one write, then the delivery
        var config = new java.util.HashMap<>(stableProofConfig());
        config.put(Metadata.INSTANCE_SECRET_BOOT, InstanceLifecycle.secretBootStamp("2026-10-01T09:00:00Z"));
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", config)
                .lastUsedAt(NAME, "2026-10-05T07:30:00Z").servesExecs();
        InstanceLifecycle.ensureReady(daemon.client(), InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.FAIL_ON_WARN);
        var requests = daemon.requests();
        var delivery = requests.subList(requests.lastIndexOf("POST /1.0/instances/" + NAME + "/exec"), requests.size());
        assertOneExec(delivery, "the delivery");
        assertEquals(6, delivery.size(), () -> "the delivery and after it:\n" + String.join("\n", requests));
    }

    @Test
    void aCaReconcileIsTwoWritesAndOneExec() {
        // With no read of the caller's: the stamp read, its authoritative read under the lock, the
        // pending stamp, the exec, the stamp
        CertificateAuthority.loadOrCreate();
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.CA_FINGERPRINT, "deadbeef")).servesExecs();
        assertTrue(CertificateAuthority.fixContainerCaIfNeeded(daemon.client(), NAME, null, msg -> {
            throw new AssertionError(msg);
        }));
        assertOneExec(daemon.requests(), "the reconcile");
        assertBudget(10, daemon, "fixContainerCaIfNeeded (stale stamp, no caller read)");
    }
}
