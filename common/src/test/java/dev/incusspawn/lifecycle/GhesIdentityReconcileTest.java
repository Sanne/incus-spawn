package dev.incusspawn.lifecycle;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.GhEnterpriseSetup;
import dev.incusspawn.util.Output;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * A GitHub Enterprise Server account reaches Git and gh in an instance whichever order a person
 * takes (#2835): one added after the build is derived into the branches on their next use, and a
 * move to an account that names no server takes the old server's helper away.
 */
@ExtendWith(TempHome.class)
class GhesIdentityReconcileTest {

    private static final String NAME = "work-1";
    private static final String NS = GhEnterpriseSetup.NAMESPACE;
    private static final String HOST = "github.acme.test";

    private static SpawnConfig config(String defaultAccount) throws Exception {
        return Jjq.spawnConfig("""
                ghes:
                  default: %s
                  accounts:
                    acme: { host: "%s", token: t }
                    bare: { token: t }
                """.formatted(defaultAccount, HOST));
    }

    @Test
    void aBuildWithTheToolButNoAccountIsStampedAsHavingNoServer() {
        var ghes = new RecordingGhes();
        ghes.lacks = true;
        var warnings = new ArrayList<String>();
        var stamps = BuildAccounts.settleIdentities(null, new SpawnConfig(), Map.of(NS, ghes), Map.of(), List.of(NS),
                Map.of(), Set.of(), Output.diagnosticsTo(warnings::add));
        assertEquals(Metadata.ACCOUNT_IDENTITY_NONE, stamps.get(Metadata.accountIdentityKey(NS)));
        assertEquals(List.of(), warnings, "nothing to say: no account was asked for");
        assertEquals(List.of(), ghes.rebaked);
    }

    @Test
    void anAccountAddedAfterTheBuildIsDerivedIntoTheBranch() throws Exception {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.accountIdentityKey(NS), Metadata.ACCOUNT_IDENTITY_NONE, Metadata.ACCOUNT_IDENTITY_VERIFIED, "true"));
        var ghes = new RecordingGhes();
        reconcile(daemon, config("acme"), ghes);
        assertEquals(List.of("acme"), ghes.rebaked);
        assertEquals(HOST, stamp(daemon));

        reconcile(daemon, config("acme"), ghes);
        assertEquals(List.of("acme"), ghes.rebaked, "derived once");
    }

    @Test
    void aMoveToAnAccountWithNoServerTakesTheOldServerAway() throws Exception {
        for (var to : List.of("bare", "inherit")) {
            var instanceConfig = new HashMap<String, String>(Map.of(
                    Metadata.accountIdentityKey(NS), HOST, Metadata.ACCOUNT_IDENTITY_VERIFIED, "true"));
            instanceConfig.put(Metadata.accountKey(NS), to);
            var daemon = new FakeIncusDaemon().container(NAME, instanceConfig);
            var ghes = new RecordingGhes();
            reconcile(daemon, config("acme"), ghes);
            assertEquals(List.of(to), ghes.rebaked, to);
            assertEquals(Metadata.ACCOUNT_IDENTITY_NONE, stamp(daemon), to);
        }
    }

    @Test
    void anotherAccountOnTheSameServerChangesNothing() throws Exception {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.accountIdentityKey(NS), HOST, Metadata.ACCOUNT_IDENTITY_VERIFIED, "true"));
        var ghes = new RecordingGhes();
        reconcile(daemon, config("acme"), ghes);
        assertEquals(List.of(), ghes.rebaked);
    }

    private static String stamp(FakeIncusDaemon daemon) {
        return daemon.instance(NAME).path("config").path(Metadata.accountIdentityKey(NS)).asText();
    }

    private static void reconcile(FakeIncusDaemon daemon, SpawnConfig config, RecordingGhes ghes) {
        var incus = spy(daemon.client());
        doReturn(true).when(incus).pollUntilReady(eq(NAME), anyInt(), any(String[].class));
        var warnings = new ArrayList<String>();
        InstanceLifecycle.reconcileAccountIdentities((IncusClient) incus, InstanceName.of(NAME), config, Map.of(NS, ghes),
                Output.diagnosticsTo(warnings::add));
        assertEquals(List.of(), warnings);
    }

    /** gh-enterprise, minus the guest: records what it was asked to re-derive. */
    private static final class RecordingGhes extends GhEnterpriseSetup {
        final List<String> rebaked = new ArrayList<>();
        boolean lacks;

        @Override
        public String rebakeForAccount(Container container, String accountName) {
            rebaked.add(accountName);
            return null;
        }

        @Override
        public boolean lacksBakedIdentity(Container container) {
            return lacks;
        }
    }
}
