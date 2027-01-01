package dev.incusspawn.lifecycle;

import io.hyperfoil.tools.jjq.value.JqObject;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.AntigravitySetup;
import dev.incusspawn.tool.GuestShell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a build container is stamped with before it starts, so the proxy serves it its
 * template's accounts (#903), and what the finished template keeps.
 */
@ExtendWith(TempHome.class)
class BuildAccountsTest {

    @Test
    void theTemplatesPinsAreStampedWithTheTemplateAsTheirOrigin() {
        var updates = BuildAccounts.startConfig(JqObject.builder(0).build(),
                Map.of("github", "bot"), "tpl-q");
        assertEquals("bot", updates.get(Metadata.accountKey("github")));
        assertEquals("template:tpl-q", updates.get(Metadata.accountOriginKey("github")));
    }

    @Test
    void theParentsBakedIdentitiesAreCleared() {
        // A copy of a parent built for another Claude auth mode: the proxy would refuse this
        // build the account its own template chose
        var config = JqObject.builder(3)
                .put(Metadata.accountIdentityKey("claude"), "oauth")
                .put(Metadata.accountIdentityKey("github"), "me")
                .put("limits.memory", "8GiB").build();
        var updates = BuildAccounts.startConfig(config, Map.of(), "tpl-q");
        assertTrue(updates.containsKey(Metadata.accountIdentityKey("claude")));
        assertNull(updates.get(Metadata.accountIdentityKey("claude")));
        assertTrue(updates.containsKey(Metadata.accountIdentityKey("github")));
        assertNull(updates.get(Metadata.accountIdentityKey("github")));
        assertFalse(updates.containsKey("limits.memory"));
    }

    @Test
    void theParentsBakedIdentitiesAreKeptForTheRebakeBeforeTheyAreCleared() {
        // settleIdentities compares these with the build's own accounts after tool
        // setup, when the pre-start write has long removed them from the container
        var config = JqObject.builder(2)
                .put(Metadata.accountIdentityKey("github"), "me#0123456789ab")
                .put(Metadata.accountKey("github"), "bot").build();
        assertEquals(Map.of("github", "me#0123456789ab"), BuildAccounts.inheritedIdentities(config));
    }

    @Test
    void noSelectionLeavesCopiedPinsAlone() {
        var config = JqObject.builder(1).put(Metadata.accountKey("github"), "bot").build();
        assertTrue(BuildAccounts.startConfig(config, Map.of(), "tpl-q").isEmpty());
    }

    @Test
    void aSelectionReplacesThePinsItWasCopiedWith() {
        var config = JqObject.builder(1).put(Metadata.accountKey("openai"), "old").build();
        var updates = BuildAccounts.startConfig(config, Map.of("github", "bot"), "tpl-q");
        assertTrue(updates.containsKey(Metadata.accountKey("openai")));
        assertNull(updates.get(Metadata.accountKey("openai")));
        assertEquals("bot", updates.get(Metadata.accountKey("github")));
    }

    @Test
    void aPinnedBuildIsKnownToTheProxyBeforeItStarts() {
        var daemon = new FakeIncusDaemon().container("tpl-q-rebuilding",
                Map.of(Metadata.accountIdentityKey("claude"), "oauth"));
        var incus = daemon.client();
        var seenByTheProxy = new ArrayList<String>();

        var started = BuildAccounts.start(incus, InstanceName.of("tpl-q-rebuilding"), Map.of("github", "bot"), "tpl-q", () -> {
            var instance = daemon.instance("tpl-q-rebuilding");
            seenByTheProxy.add(instance.path("status").asText() + " "
                    + instance.path("config").path(Metadata.STATIC_IP).asText() + " "
                    + instance.path("config").path(Metadata.accountKey("github")).asText());
        });

        assertEquals(List.of("Stopped " + started.address() + " bot"), seenByTheProxy,
                "the proxy is told the address and pins before the build starts");
        assertEquals(List.of("tpl-q-rebuilding start"), daemon.stateActions());
        var config = daemon.instance("tpl-q-rebuilding").path("config");
        assertEquals(started.address(), config.path(Metadata.STATIC_IP).asText());
        assertFalse(config.has(Metadata.accountIdentityKey("claude")),
                "a parent's stamp would have the proxy refuse this build its own account");
        assertEquals(Map.of("claude", "oauth"), started.inheritedIdentities());
    }

    @Test
    void aBuildUsingDefaultsAlsoGetsAnAddressAndFreshProofs() {
        var daemon = new FakeIncusDaemon().container("tpl-q-rebuilding",
                Map.of(Metadata.accountIdentityKey("claude"), "oauth"));
        var refreshes = new ArrayList<String>();
        var started = BuildAccounts.start(daemon.client(), InstanceName.of("tpl-q-rebuilding"), Map.of(), "tpl-q",
                () -> refreshes.add("refresh"));
        assertNotNull(started.address());
        assertEquals(List.of("refresh"), refreshes);
        var config = daemon.instance("tpl-q-rebuilding").path("config");
        assertFalse(config.has(Metadata.accountIdentityKey("claude")));
        var secret = started.guestEnv().get(dev.incusspawn.proxy.InstanceSecret.DELIVERY_ENV);
        assertEquals(dev.incusspawn.proxy.InstanceSecret.sha256(secret), config.path(Metadata.INSTANCE_SECRET_SHA256).asText(""));
        assertEquals(dev.incusspawn.proxy.ProofVerifier.stamp(started.guestEnv().get(dev.incusspawn.proxy.CredentialProof.DELIVERY_ENV), dev.incusspawn.proxy.ProofToken.declared()),
                config.path(Metadata.INSTANCE_PROOF_SHA256).asText(""));
        BuildAccounts.revoke(daemon.client(), "tpl-q-rebuilding");
        assertEquals("", daemon.instance("tpl-q-rebuilding").path("config").path(Metadata.INSTANCE_PROOF_SHA256).asText(""));
    }

    @Test
    void pinsCopiedFromTheParentAreServedToo() {
        var daemon = new FakeIncusDaemon().container("tpl-q-rebuilding",
                Map.of(Metadata.accountKey("github"), "bot"));

        var started = BuildAccounts.start(daemon.client(), InstanceName.of("tpl-q-rebuilding"), Map.of(), "tpl-q", () -> {});

        assertNotNull(started.address());
    }

    @Test
    void aFinishedTemplateKeepsTheStampsItDidNotReplace() {
        // gh's credential is gone from config.yaml, so the build derived nothing for it, but the
        // parent's .gitconfig is still in the rootfs
        var stamps = BuildAccounts.identityStamps(Map.of("claude", "api-key"),
                Map.of("claude", "oauth", "github", "me#0123456789ab"), java.util.Set.of());
        assertEquals(Map.of(Metadata.accountIdentityKey("claude"), "api-key",
                Metadata.accountIdentityKey("github"), "me#0123456789ab"), stamps);
    }

    /** Runs the script the build sends, with the guest's home and profile directory moved under {@code home}. */
    @Test
    void clearGuestProofsRemovesAgysLookAlikesAndKeepsARealToken(@TempDir Path home) throws Exception {
        var daemon = new FakeIncusDaemon().container("tpl-q-rebuilding", Map.of()).servesExecs();
        BuildAccounts.clearGuestProofs(daemon.client(), "tpl-q-rebuilding");
        var scripts = daemon.execs().stream().map(e -> e.command().getLast())
                .filter(s -> s.contains(AntigravitySetup.TOKEN_PATH)).toList();
        assertEquals(1, scripts.size(), "one command clears agy's token file: " + scripts);
        var script = scripts.getFirst().replace("/home/agentuser", home.toString())
                .replace("/etc/profile.d", home.resolve("profile.d").toString());

        GuestShell.run(home, Map.of(), "sh", "-c", script); // no token file: nothing to do, and no failure

        var dir = Files.createDirectories(home.resolve(".gemini/antigravity-cli"));
        var flags = List.of(dir.resolve("antigravity-oauth-token-unified-session"), home.resolve(".gemini/antigravity-unified-session"));
        for (var token : List.of(dir.resolve("antigravity-oauth-token"), dir.resolve("antigravity-oauth-token-unified"))) {
            clearsLookAlikesAlone(home, script, token, flags);
        }
    }

    private static void clearsLookAlikesAlone(Path home, String script, Path token, List<Path> flags) throws Exception {
        for (var flag : flags) Files.writeString(flag, "");
        var real = "{\"token\":{\"access_token\":\"ya29.a-real-token\",\"refresh_token\":\"1//a-real-token\"}}";
        Files.writeString(token, real);
        GuestShell.run(home, Map.of(), "sh", "-c", script);
        assertEquals(real, Files.readString(token), "a real sign-in is kept");
        var unified = token.endsWith("antigravity-oauth-token-unified");
        for (var flag : flags) assertEquals(unified, Files.exists(flag), "agy still reads the sign-in that is kept: " + token);

        Files.writeString(token, "{\"token\":{\"access_token\":\"ya29.isx_0123456789abcdef0123456789abcdef\"}}");
        GuestShell.run(home, Map.of(), "sh", "-c", script);
        assertFalse(Files.exists(token), "the build's look-alikes are removed");
        for (var flag : flags) assertFalse(Files.exists(flag), "a flag for no token file would hide an older one");
    }
}
