package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The Rex bridge runs a command in a guest for each connection it relays (#3393). Only the bridge
 * may: nothing that handles a guest's request (MITM routing, the WebSocket relay, {@code McpBridge},
 * host routes) may reach that exec, or a guest could make the proxy run a command in another
 * instance. A change that needs one of these is a change to the trust model, and should have to
 * edit this list to happen.
 */
class RexBridgeExecGateTest {

    private static final Path PACKAGE = Path.of("src/main/java/dev/incusspawn/proxy");

    /** The same package in common, whose classes the proxy loads beside its own. */
    private static final Path COMMON_PACKAGE = Path.of("../common/src/main/java/dev/incusspawn/proxy");

    /**
     * The common classes that run a guest command for the CLI, never for a proxy request: the CA's
     * install, the MCP client check and the resolv.conf repair. A new one here is a review decision.
     */
    private static final Set<String> CLI_EXEC_USERS = Set.of(
            "CertificateAuthority.java", "McpClientCheck.java", "ProxyConfig.java");

    /** Text that reaches a guest exec, and the files allowed to contain it. */
    private static final Map<String, Set<String>> GUARDED = Map.of(
            "GuestExec", union(Set.of("RexTailscaleBridge.java"), CLI_EXEC_USERS),
            "execRelay", Set.of("RexTailscaleBridge.java"),
            "GuestRelay", Set.of("RexTailscaleBridge.java"),
            "execBidirectional", Set.of(),
            "shellExec", Set.of(),
            "guestExec", Set.of(),
            // Only its lifecycle (forHost, configure, start, stop) is reached from MitmProxy
            "RexTailscaleBridge", Set.of("RexTailscaleBridge.java", "MitmProxy.java"));

    /** What MitmProxy may call on the bridge. */
    private static final Set<String> LIFECYCLE = Set.of("forHost", "configure", "start", "stop");

    @Test
    void onlyTheRexBridgeReachesAGuestExec() throws IOException {
        var violations = new ArrayList<String>();
        List<Path> sources;
        sources = new ArrayList<>();
        for (var dir : List.of(PACKAGE, COMMON_PACKAGE)) {
            try (var files = Files.walk(dir)) {
                files.filter(p -> p.toString().endsWith(".java")).forEach(sources::add);
            }
        }
        assertEquals(true, sources.stream().anyMatch(p -> p.startsWith(COMMON_PACKAGE)), "common's package was read");
        for (var source : sources) {
            var text = Files.readString(source);
            var file = source.getFileName().toString();
            GUARDED.forEach((needle, allowedIn) -> {
                if (text.contains(needle) && !allowedIn.contains(file)) violations.add(file + " contains " + needle);
            });
        }
        assertEquals(List.of(), violations);
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        var all = new java.util.HashSet<>(a);
        all.addAll(b);
        return Set.copyOf(all);
    }

    @Test
    void mitmProxyReachesOnlyTheBridgesLifecycle() throws IOException {
        // MitmProxy names the bridge rexBridge, and its local copies rex
        var text = Files.readString(PACKAGE.resolve("MitmProxy.java"));
        var called = new java.util.TreeSet<String>();
        var calls = java.util.regex.Pattern.compile("\\b(?:RexTailscaleBridge|rexBridge|rex)\\s*(?:\\.|::)\\s*(\\w+)").matcher(text);
        while (calls.find()) called.add(calls.group(1));
        called.removeAll(LIFECYCLE);
        assertEquals(Set.of(), called);
    }
}
