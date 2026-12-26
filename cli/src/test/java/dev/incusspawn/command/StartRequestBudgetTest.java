package dev.incusspawn.command;

import dev.incusspawn.Platform;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.HealthEndpoint;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.tool.GhSetup;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * Pins every Incus request {@code isx start} makes, through the command itself: the proxy's real
 * health check against a proxy answering on the bridge's address, {@code isx shell}'s preparation
 * ({@link InstancePrep}) and the GUI check, for an instance in good order. A stopped container's
 * readiness wait is stubbed, as in {@code InstanceLifecycleRequestBudgetTest}, so its exec is not
 * counted here. A script or an orchestrator resuming a workspace waits for each one, and
 * {@code isx ssh-proxy --start} pays the same, after its own read, before connecting to an instance
 * it has to prepare.
 *
 * <p>Exact, so they ratchet: more is a latency regression; fewer is an improvement, so lower the
 * budget here in the same change.
 */
@ExtendWith(IsolatedHome.class)
class StartRequestBudgetTest {

    private static final String NAME = "dev";
    private static final String INSTANCE = "/1.0/instances/" + NAME;
    private static final String BRIDGE = "GET /1.0/networks/incusbr0";
    /**
     * A wait's long-poll length: a bounded exec's is the whole seconds its limit has left, so it
     * says how long the run took to get there, not what was asked.
     */
    private static final Pattern WAIT_TIMEOUT = Pattern.compile("(/wait)\\?timeout=\\d+$");

    private static final String WITH_TOKEN = """
            github:
              accounts:
                me:
                  token: "ghp_userA"
                  email: "me@example.com"
              default: me
            """;

    @Test
    void startingAStoppedContainer() throws Exception {
        var daemon = daemon("Stopped");
        var incus = spy(daemon.client());
        // The guest answers the readiness wait at once; its exec is not counted here
        doReturn("").when(incus).waitForReady(eq(NAME), any(), any(), anyMap());
        var requests = start(daemon, incus);

        // The read, the one bridge read (the health check's on Linux, which the subnet check and
        // the resolv.conf decision take; on macOS the proxy is asked on loopback, so that decision
        // reads it), the secret's hash, the start and its wait, the boot's read and stamp. The
        // readiness exec wrote resolv.conf, so no exec follows.
        var expected = new ArrayList<>(List.of("GET " + INSTANCE));
        if (Platform.isLinux()) expected.add(BRIDGE);
        expected.addAll(List.of("PATCH " + INSTANCE,
                "PUT " + INSTANCE + "/state", "GET /1.0/operations/op-1/wait",
                "GET " + INSTANCE, "PATCH " + INSTANCE));
        if (!Platform.isLinux()) expected.add(BRIDGE);
        assertBudget(expected, requests);
        assertEquals(List.of(), daemon.execs(), "the instance records the bridge's gateway, so resolv.conf is not checked again");
    }

    @Test
    void startingARunningContainer() throws Exception {
        var daemon = daemon("Running").servesExecs();
        var requests = start(daemon, daemon.client());

        // The read, the one bridge read, then resolv.conf's check, which repairs a wrong file in the same exec: its POST, four WebSockets (its
        // control and one per fd) and its wait. The CA check and the account reconcile decide from
        // the read.
        assertBudget(List.of("GET " + INSTANCE, BRIDGE,
                "POST " + INSTANCE + "/exec", "GET /1.0/operations/exec-1/wait"), requests);
        assertEquals(8, requests.size(), () -> String.join("\n", requests));
        assertEquals(1, daemon.execs().size(), () -> "resolv.conf's check alone: " + daemon.execs());
    }

    /** A container branched by this isx: its identity current, its secret stamped, its gateway the bridge's. */
    private static FakeIncusDaemon daemon(String status) throws Exception {
        var config = IsolatedHome.seed(WITH_TOKEN);
        var stamps = new HashMap<>(Map.of(
                Metadata.PARENT, "tpl-dev",
                Metadata.PROFILE, "tpl-dev",
                Metadata.STATIC_GATEWAY, "127.0.0.1",
                Metadata.ACCOUNT_IDENTITY_VERIFIED, "true",
                Metadata.accountIdentityKey("github"), new GhSetup().bakedAccountIdentity(config, "me")));
        InstanceSecret.stampInto(stamps);
        return new FakeIncusDaemon().instance(NAME, "container", status, stamps).ipFiltering(NAME, "true")
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"));
    }

    /** Runs {@code isx start} against {@code incus} and returns what it asked Incus. */
    private static List<String> start(FakeIncusDaemon daemon, IncusClient incus) throws Exception {
        var command = new StartCommand();
        command.name = NAME;
        try (var health = HealthEndpoint.serve()) {
            RecordingOutput.during(() -> assertEquals(0,
                    assertDoesNotThrow(() -> command.start(incus, new StartStopCommandTest.Locks())).getResultValue()));
            assertEquals(1, health.asked(), "the drift check judges the health check's own answer");
        }
        return daemon.requests();
    }

    /**
     * {@code expected} is every request but the WebSockets an exec opens, whose order varies, with
     * each wait's {@link #WAIT_TIMEOUT} left off.
     */
    private static void assertBudget(List<String> expected, List<String> requests) {
        assertEquals(expected, requests.stream().filter(r -> !r.startsWith("WS "))
                        .map(r -> WAIT_TIMEOUT.matcher(r).replaceFirst("$1")).toList(),
                () -> "isx start:\n  " + String.join("\n  ", requests)
                        + "\nMore is a latency regression; fewer is an improvement -- lower the budget.");
    }
}
