package dev.incusspawn.lifecycle;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.ProxyHealthCheck;
import io.hyperfoil.tools.jjq.value.JqObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Incus copies every {@code user.incus-spawn.*} key of a branch's source, and one that was about the
 * source alone stayed on the branch, silently, more than once (#3858, #3894, #3884). So the keys a
 * branch of an instance keeps are listed here, and any other key of {@link Metadata}, one added
 * later included, must be dropped or written anew.
 *
 * <p>Devices have no such list. Each one a person chooses for an instance has a key beside it
 * ({@code kvm-enabled}, {@code gui-enabled}, {@code inbox-source}), so a new one is met here by its
 * key: whoever drops that must drop the device too.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class BranchKeepsOnlyListedKeysTest {

    private static final String NAMESPACE = "example";
    private static final String SOURCES = "the-source-instances-own";

    private static final String WHAT_TO_DO = "a key about the source alone is unset by the copy request"
            + " (IncusClient.copy, BranchFlow), its device removed; one a branch should keep is listed here, with why";

    /** What a branch has of its source for good. */
    private static final Set<String> KEPT = Set.of(
            // How the image both run was built
            Metadata.PROFILE, Metadata.PROJECT, Metadata.BUILD_VERSION, Metadata.BUILD_SHA, Metadata.BUILD_SOURCE,
            Metadata.DEFINITION_SHA, Metadata.INSTANCE_MODE, Metadata.MEMORY_NEED, Metadata.DISK_REFERENCED,
            Metadata.HOST_REPOSITORIES, Metadata.HOST_RESOURCES,
            Metadata.WORKDIR, Metadata.SHELL_COMMAND, Metadata.DEFAULT_ACTION,
            // What is in the disk the copy took
            Metadata.CA_FINGERPRINT, Metadata.SSH_SETUP,
            Metadata.accountIdentityKey(NAMESPACE), Metadata.ACCOUNT_IDENTITY_VERIFIED,
            // What untrusted code left in that disk: dropping one would trust the branch
            Metadata.UNTRUSTED_LINEAGE, Metadata.DNF_CACHE_WITHHELD,
            // Goes with the account pin, which a branch keeps unless it is given another
            Metadata.accountOriginKey(NAMESPACE),
            // Decided anew only for a build with zmx, which this source has not
            Metadata.ZMX_WITHHELD);

    /** What a branch has besides until it is configured, and for good if isx is killed first. */
    private static final Set<String> UNTIL_CONFIGURED = Set.of(
            // The source's restriction, not yet lifted: less than the branch was to have, never more
            Metadata.NETWORK_MODE, Metadata.AIRGAP_MASKED, Metadata.PROXY_GATEWAY,
            // Beside devices, which no copy request can take off
            Metadata.KVM_ENABLED, Metadata.INBOX_SOURCE);

    private static Map<String, String> everyKey() throws IllegalAccessException {
        var keys = new TreeMap<String, String>();
        for (var field : Metadata.class.getFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) continue;
            var key = (String) field.get(null);
            if (!key.startsWith(Metadata.PREFIX) || key.equals(Metadata.PREFIX)) continue;
            // A prefix alone is no key: the one below it is per namespace
            if (key.endsWith(".")) key += NAMESPACE;
            if (!key.endsWith("-")) keys.put(key, SOURCES);
        }
        return keys;
    }

    /** A source with every key, branched by {@code daemon}; the keys whose value the branch has from it. */
    private static Set<String> keptFrom(FakeIncusDaemon daemon, boolean interrupted) throws Exception {
        var source = everyKey();
        // What isx reads on the way must be readable
        source.put(Metadata.TYPE, Metadata.TYPE_BASE);
        source.put(Metadata.NETWORK_MODE, NetworkMode.PROXY_ONLY.name());
        source.put(Metadata.BUILD_SOURCE, "{}");
        source.put(Metadata.HOST_RESOURCES, "[]");
        source.put(Metadata.HOST_REPOSITORIES, "{}");
        // Kept, and refused where the host has no such account (BranchFlowAccountsTest)
        source.remove(Metadata.accountKey(NAMESPACE));
        daemon.container("dev-1", source);

        var request = new BranchFlow.Request("dev-1", "dev-2", null, null, NetworkMode.FULL,
                null, null, null, null, null, false, null);
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (incus, bridge) -> ProxyHealthCheck.Reached.UNKNOWN;
        try {
            var preflight = BranchFlow.preflight(daemon.client(), request, Map.of());
            if (interrupted) assertThrows(RuntimeException.class, () -> BranchFlow.create(daemon.client(), preflight));
            else BranchFlow.create(daemon.client(), preflight);
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }

        var kept = new TreeSet<String>();
        ((JqObject) daemon.instance("dev-2").path("config")).forEach((key, value) -> {
            if (value.asText("").equals(source.get(key))) kept.add(key);
        });
        return kept;
    }

    private static void assertKept(Set<String> listed, Set<String> kept) {
        var unlisted = new TreeSet<>(kept);
        unlisted.removeAll(listed);
        assertEquals(Set.of(), unlisted, WHAT_TO_DO);
        assertEquals(new TreeSet<>(listed), kept, "a listed key the branch no longer keeps");
    }

    @Test
    void aBranchKeepsNoOtherKeyOfItsSource() throws Exception {
        assertKept(KEPT, keptFrom(new FakeIncusDaemon(), false));
    }

    @Test
    void norDoesOneInterruptedRightAfterItsCopy() throws Exception {
        var expected = new TreeSet<>(KEPT);
        expected.addAll(UNTIL_CONFIGURED);
        assertKept(expected, keptFrom(new FakeIncusDaemon().refuseWritesContaining("limits.memory"), true));
    }
}
