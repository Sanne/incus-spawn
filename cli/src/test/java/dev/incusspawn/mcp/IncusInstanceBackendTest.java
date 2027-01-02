package dev.incusspawn.mcp;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JqObject;
import dev.incusspawn.tui.InstanceLockManager;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IncusInstanceBackendTest {

    private final IncusClient incus = mock(IncusClient.class);
    private final IncusInstanceBackend backend = new IncusInstanceBackend(incus, mock(InstanceLockManager.class));

    @Test
    void anAgentCannotMakeAnotherCoordinator() {
        // #915: whatever the stamps say, no copy made through isx mcp may call isx mcp.
        var info = new InstanceBackend.TemplateInfo("tpl-dev", "", true, false, java.util.List.of(), null, false,
                java.util.Map.of());
        var stamps = java.util.Map.of(Metadata.MCP_OWNER, "alice", Metadata.MCP_CALLER, "now");
        assertThrows(IllegalArgumentException.class, () -> backend.create(info, "mcp-x", stamps, NetworkMode.FULL));
        assertThrows(IllegalArgumentException.class, () -> backend.fork(info, "mcp-src", "mcp-x", stamps, NetworkMode.FULL));
        org.mockito.Mockito.verifyNoInteractions(incus);
    }

    @Test
    void anAgentCannotMakeAWorkshopInstance() {
        // #3337: only the host's isx workshop stamps one, so no agent reaches the workshop server
        var info = new InstanceBackend.TemplateInfo("tpl-dev", "", true, false, java.util.List.of(), null, false,
                java.util.Map.of());
        var stamps = java.util.Map.of(Metadata.MCP_OWNER, "alice", Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession());
        assertThrows(IllegalArgumentException.class, () -> backend.create(info, "mcp-x", stamps, NetworkMode.FULL));
        assertThrows(IllegalArgumentException.class, () -> backend.fork(info, "mcp-src", "mcp-x", stamps, NetworkMode.FULL));
        org.mockito.Mockito.verifyNoInteractions(incus);
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(dev.incusspawn.command.IsolatedHome.class)
    void aBoxIncusRestartedItselfGetsItsSecretOnceAndThenCostsNothing() {
        // #1975: after a host reboot Incus brings a running box back with an empty /run/isx and a
        // new last_used_at; isx mcp ran commands in it as it was, so Claude in it got a 401
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("box", "container", "Running", java.util.Map.of(
                        Metadata.INSTANCE_SECRET_SHA256, dev.incusspawn.proxy.InstanceSecret.sha256(dev.incusspawn.proxy.InstanceSecret.generate()),
                        Metadata.INSTANCE_SECRET_BOOT, "2026-11-02T19:04:00Z proofs-v4:"))
                .lastUsedAt("box", "2026-11-03T16:33:00.123456789Z");
        var delivered = new java.util.ArrayList<String>();
        var client = org.mockito.Mockito.spy(daemon.client());
        org.mockito.Mockito.doAnswer(call -> {
            java.util.Map<String, String> env = call.getArgument(1);
            if (env.containsKey(dev.incusspawn.proxy.InstanceSecret.DELIVERY_ENV)) delivered.add(env.get(dev.incusspawn.proxy.InstanceSecret.DELIVERY_ENV));
            return new IncusClient.ExecResult(0, "", "");
        }).when(client).shellExecWithin(org.mockito.ArgumentMatchers.eq("box"), org.mockito.ArgumentMatchers.anyMap(),
                org.mockito.ArgumentMatchers.any(java.time.Duration.class), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any(String[].class));
        var real = new IncusInstanceBackend(client, mock(InstanceLockManager.class));

        real.giveSecretIfMissing("box", real.metadata("box"));
        assertEquals(1, delivered.size(), daemon.requests()::toString);
        assertEquals(dev.incusspawn.proxy.InstanceSecret.sha256(delivered.getFirst()),
                daemon.instance("box").path("config").pathText(Metadata.INSTANCE_SECRET_SHA256, ""));

        var metadata = real.metadata("box");
        var requests = daemon.requests().size();
        real.giveSecretIfMissing("box", metadata);
        assertEquals(1, delivered.size(), "once per boot, not once per exec");
        assertEquals(requests, daemon.requests().size(), "a boot holding its secret is judged from the read the call made");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(dev.incusspawn.command.IsolatedHome.class)
    void aVmsGuestIsAskedOncePerBootNotOncePerExec() {
        // Only the guest knows whether a VM holds its secret: a probe per exec would cost every one
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("vm", "virtual-machine", "Running", java.util.Map.of())
                .lastUsedAt("vm", "2026-11-03T16:33:00Z");
        var client = org.mockito.Mockito.spy(daemon.client());
        var probes = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            probes.incrementAndGet();
            return new IncusClient.ExecResult(0, "", ""); // holds its secret
        }).when(client).shellExecWithin(org.mockito.ArgumentMatchers.eq("vm"), org.mockito.ArgumentMatchers.any(java.time.Duration.class),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(String[].class));
        var real = new IncusInstanceBackend(client, mock(InstanceLockManager.class));

        real.giveSecretIfMissing("vm", real.metadata("vm"));
        real.giveSecretIfMissing("vm", real.metadata("vm"));
        assertEquals(1, probes.get());

        daemon.lastUsedAt("vm", "2026-11-04T08:00:00Z"); // Incus restarted it
        real.giveSecretIfMissing("vm", real.metadata("vm"));
        assertEquals(2, probes.get(), "a new boot is asked again");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(dev.incusspawn.command.IsolatedHome.class)
    void aVmWhoseProbeCannotBeReadIsAskedAgainOnlyAfterAWhile() {
        // Its guest's root makes the probe exit 1, or run to its limit: asking on every call would
        // cost each one the probe's limit and a warning; never asking again would leave a guest
        // that was only slow without its secret
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("vm", "virtual-machine", "Running", java.util.Map.of())
                .lastUsedAt("vm", "2026-11-03T16:33:00Z");
        var client = org.mockito.Mockito.spy(daemon.client());
        var probes = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            probes.incrementAndGet();
            return new IncusClient.ExecResult(1, "", "");
        }).when(client).shellExecWithin(org.mockito.ArgumentMatchers.eq("vm"), org.mockito.ArgumentMatchers.any(java.time.Duration.class),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(String[].class));
        var real = new IncusInstanceBackend(client, mock(InstanceLockManager.class));
        var now = new java.util.concurrent.atomic.AtomicLong();
        real.nanoClock = now::get;

        real.giveSecretIfMissing("vm", real.metadata("vm"));
        real.giveSecretIfMissing("vm", real.metadata("vm"));
        assertEquals(1, probes.get());
        assertEquals(java.util.List.of(), daemon.stateActions(), "and its VM is not restarted");

        now.addAndGet(IncusInstanceBackend.UNREAD_RETRY.toNanos());
        real.giveSecretIfMissing("vm", real.metadata("vm"));
        assertEquals(2, probes.get(), "a guest that was only slow is asked again in a while, and gets its secret once it answers");

        daemon.lastUsedAt("vm", "2026-11-04T08:00:00Z");
        real.giveSecretIfMissing("vm", real.metadata("vm"));
        assertEquals(3, probes.get(), "a new boot is asked again");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(dev.incusspawn.command.IsolatedHome.class)
    void aContainerWhoseDeliveryIsCutOffIsGivenItsSecretAgainOnlyAfterAWhile() {
        // Its guest's root blocks the delivery: the boot stamp is unset, so without a pause every
        // call would deliver again and wait out the delivery's limit
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("box", "container", "Running", java.util.Map.of(
                        Metadata.INSTANCE_SECRET_SHA256, dev.incusspawn.proxy.InstanceSecret.sha256(dev.incusspawn.proxy.InstanceSecret.generate()),
                        Metadata.INSTANCE_SECRET_BOOT, "2026-11-02T19:04:00Z proofs-v4:"))
                .lastUsedAt("box", "2026-11-03T16:33:00.123456789Z")
                .execHangs("isx_secret=$");
        var real = new IncusInstanceBackend(daemon.clientWithBoundedExecsCappedAt(java.time.Duration.ofMillis(300)),
                mock(InstanceLockManager.class));
        var now = new java.util.concurrent.atomic.AtomicLong();
        real.nanoClock = now::get;

        real.giveSecretIfMissing("box", real.metadata("box"));
        real.giveSecretIfMissing("box", real.metadata("box"));
        assertEquals(1, daemon.killedExecs());

        now.addAndGet(IncusInstanceBackend.UNREAD_RETRY.toNanos());
        real.giveSecretIfMissing("box", real.metadata("box"));
        assertEquals(2, daemon.killedExecs(), "a guest that was only slow is given its secret again in a while");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(dev.incusspawn.command.IsolatedHome.class)
    void aContainerWhoseDeliveryFailsIsGivenItsSecretAgainOnlyAfterAWhile() {
        // Its guest's root makes the delivery exit 1, which it may do just inside the limit: without
        // a pause every call would wait that out again
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("box", "container", "Running", java.util.Map.of(
                        Metadata.INSTANCE_SECRET_SHA256, dev.incusspawn.proxy.InstanceSecret.sha256(dev.incusspawn.proxy.InstanceSecret.generate()),
                        Metadata.INSTANCE_SECRET_BOOT, "2026-11-02T19:04:00Z proofs-v4:"))
                .lastUsedAt("box", "2026-11-03T16:33:00.123456789Z");
        var client = org.mockito.Mockito.spy(daemon.client());
        var deliveries = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            deliveries.incrementAndGet();
            return new IncusClient.ExecResult(1, "", "");
        }).when(client).shellExecWithin(org.mockito.ArgumentMatchers.eq("box"), org.mockito.ArgumentMatchers.anyMap(),
                org.mockito.ArgumentMatchers.any(java.time.Duration.class), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any(String[].class));
        var real = new IncusInstanceBackend(client, mock(InstanceLockManager.class));
        var now = new java.util.concurrent.atomic.AtomicLong();
        real.nanoClock = now::get;

        real.giveSecretIfMissing("box", real.metadata("box"));
        real.giveSecretIfMissing("box", real.metadata("box"));
        assertEquals(1, deliveries.get());

        now.addAndGet(IncusInstanceBackend.UNREAD_RETRY.toNanos());
        real.giveSecretIfMissing("box", real.metadata("box"));
        assertEquals(2, deliveries.get(), "a guest that failed once is given its secret again in a while");
    }

    @Test
    void onlyAnInstanceIncusSaysIsMissingReadsAsGone() {
        when(incus.instanceMetadataOrThrow("gone")).thenReturn(null);
        assertNull(backend.metadata("gone"));
    }

    @Test
    void theStatusComesFromTheSameReadAsTheConfig() {
        var instance = JqObject.builder(2)
                .put("status", "Stopped")
                .put("config", JqObject.builder(2)
                        .put(Metadata.MCP_SESSION, "2-200")
                        .put("volatile.uuid", "x")
                        .build())
                .build();
        when(incus.instanceMetadataOrThrow("dev")).thenReturn(instance);
        var metadata = backend.metadata("dev");
        assertTrue(InstanceBackend.stopped(metadata));
        assertEquals(java.util.Set.of(Metadata.MCP_SESSION, InstanceBackend.STATUS), metadata.keySet());
    }

    @Test
    void aFailedReadIsNotMistakenForAGoneInstance() {
        // A 403 or 500 said nothing about the instance: reading it as gone abandoned live ones (#858).
        when(incus.instanceMetadataOrThrow("dev")).thenThrow(new IncusException("Failed to read instance 'dev' (HTTP 500)"));
        assertThrows(ToolError.class, () -> backend.metadata("dev"));
    }

    @Test
    void theSweepMarksBeforeItReadsTheHolderAndBacksOffWhenAdopted() {
        var locks = mock(InstanceLockManager.class);
        when(locks.tryAcquire("orphan", Metadata.OP_DELETING)).thenReturn(Optional.of(() -> { }));
        var sweeper = new IncusInstanceBackend(incus, locks);
        var adopted = JqObject.builder(2)
                .put("name", "orphan")
                .put("config", JqObject.builder(1).put(Metadata.MCP_SESSION, "3-300").build())
                .build();
        when(incus.instanceMetadataOrThrow("orphan")).thenReturn(adopted);

        assertFalse(sweeper.destroyIfHeldBy("orphan", "2-200", false));

        // The mark first, then the read: an adoption stamping in between is seen here, and one
        // stamping after sees the mark (McpSession.adopt).
        var order = inOrder(incus);
        order.verify(incus).configSet("orphan", Metadata.PENDING_OP, Metadata.OP_DELETING); // strictly, not setPendingOperation
        order.verify(incus).instanceMetadataOrThrow("orphan");
        order.verify(incus).configUnset("orphan", Metadata.PENDING_OP); // strictly: a mark left behind would never go
        verify(incus, never()).delete(anyString(), anyBoolean());
    }

    @Test
    void aDormantOrphanIsStampedBeforeItIsStoppedAndOnlyWhileStillHeld() {
        var locks = mock(InstanceLockManager.class);
        when(locks.tryAcquire(anyString(), org.mockito.ArgumentMatchers.eq(Metadata.OP_STOPPING)))
                .thenReturn(Optional.of(() -> { }));
        var sweeper = new IncusInstanceBackend(incus, locks);
        var held = io.hyperfoil.tools.jjq.value.JqObject.builder(2)
                .put("status", "Running")
                .put("config", io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                        .put(Metadata.MCP_SESSION, "2-200").build())
                .build();
        when(incus.instanceMetadataOrThrow("hung")).thenReturn(held);
        var adopted = io.hyperfoil.tools.jjq.value.JqObject.builder(2)
                .put("status", "Running")
                .put("config", io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                        .put(Metadata.MCP_SESSION, "3-300").build())
                .build();
        when(incus.instanceMetadataOrThrow("adopted")).thenReturn(adopted);
        var stamps = java.util.Map.of(Metadata.MCP_DORMANT, "2026-10-06T00:00:00Z 2-200");

        assertTrue(sweeper.stopIfHeldBy("hung", "2-200", stamps));
        assertFalse(sweeper.stopIfHeldBy("adopted", "2-200", stamps));

        // Stopped without its stamp, the next sweep would destroy it as any stopped orphan.
        var order = inOrder(incus);
        order.verify(incus).configSet("hung", Metadata.PENDING_OP, Metadata.OP_STOPPING);
        order.verify(incus).instanceMetadataOrThrow("hung");
        order.verify(incus).configUpdate("hung", new java.util.HashMap<String, Object>(stamps));
        order.verify(incus).stop("hung");
        order.verify(incus).configUnset("hung", Metadata.PENDING_OP);
        verify(incus, never()).stop("adopted");
        verify(incus).configUnset("adopted", Metadata.PENDING_OP);
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path keptDir;

    @Test
    void bothStopsReadTheGuestJustBeforeTheyStopIt() {
        var locks = mock(InstanceLockManager.class);
        when(locks.tryAcquire(anyString(), org.mockito.ArgumentMatchers.eq(Metadata.OP_STOPPING)))
                .thenReturn(Optional.of(() -> { }));
        var backend = new IncusInstanceBackend(incus, locks);
        backend.kept = () -> new dev.incusspawn.command.KeptReads(keptDir);
        var held = io.hyperfoil.tools.jjq.value.JqObject.builder(3)
                .put("status", "Running")
                .put("created_at", "2026-11-01T00:00:00Z")
                .put("config", io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                        .put(Metadata.MCP_SESSION, "2-200").build())
                .build();
        when(incus.instanceMetadataOrThrow("held")).thenReturn(held);

        assertTrue(backend.stopIfHeldBy("held", "2-200", java.util.Map.of()));
        backend.stop("mine", "2026-11-01T00:00:00Z", "2026-11-01T01:00:00Z");

        // Kept for the overview, which shows it while the instance is stopped (#2752)
        var order = inOrder(incus);
        order.verify(incus).execProbe(org.mockito.ArgumentMatchers.eq("held"), org.mockito.ArgumentMatchers.anyInt(),
                anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
        order.verify(incus).stop("held");
        order.verify(incus).execProbe(org.mockito.ArgumentMatchers.eq("mine"), org.mockito.ArgumentMatchers.anyInt(),
                anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
        order.verify(incus).stop("mine");
        var kept = new dev.incusspawn.command.KeptReads(keptDir);
        org.junit.jupiter.api.Assertions.assertNotNull(kept.get("held", "2026-11-01T00:00:00Z"));
        org.junit.jupiter.api.Assertions.assertNotNull(kept.get("mine", "2026-11-01T00:00:00Z"));
    }

    @Test
    void aStopThatFailsTakesItsDormantStampBackFromARunningInstance() {
        var locks = mock(InstanceLockManager.class);
        when(locks.tryAcquire("hung", Metadata.OP_STOPPING)).thenReturn(Optional.of(() -> { }));
        var sweeper = new IncusInstanceBackend(incus, locks);
        var held = io.hyperfoil.tools.jjq.value.JqObject.builder(2)
                .put("status", "Running")
                .put("config", io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                        .put(Metadata.MCP_SESSION, "2-200").build())
                .build();
        when(incus.instanceMetadataOrThrow("hung")).thenReturn(held);
        org.mockito.Mockito.doThrow(new IncusException("Failed to stop hung")).when(incus).stop("hung");

        assertThrows(ToolError.class, () -> sweeper.stopIfHeldBy("hung", "2-200",
                java.util.Map.of(Metadata.MCP_DORMANT, "2026-10-06T00:00:00Z 2-200")));
        // Left behind, a later stop by anything else would get the sweep's longer grace period.
        var unset = new java.util.HashMap<String, Object>();
        unset.put(Metadata.MCP_DORMANT, null);
        verify(incus).configUpdate("hung", unset);
        verify(incus).clearPendingOperation("hung");
    }

    @Test
    void aTemplatesDelegateModelIsTheOneItsChainFoldsTo() throws Exception {
        var base = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-base\ntools:\n  - claude: {model: claude-sonnet-5-5}\n");
        var child = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-child\nparent: tpl-base\ntools:\n  - claude: {model: claude-opus-5-5}\n");
        var plain = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-plain\ntools:\n  - claude\n");
        // A child re-listing the tool changes only what it writes, and a null resets the model (#2934).
        var relisted = dev.incusspawn.config.ImageDef.parseYaml(
                "name: tpl-relisted\nparent: tpl-base\ntools:\n  - claude: {attribution-commit: x}\n");
        var reset = dev.incusspawn.config.ImageDef.parseYaml(
                "name: tpl-reset\nparent: tpl-base\ntools:\n  - claude: {model: null}\n");
        var unlisted = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-unlisted\nparent: tpl-base\n");
        var defs = java.util.Map.of("tpl-base", base, "tpl-child", child, "tpl-plain", plain,
                "tpl-relisted", relisted, "tpl-unlisted", unlisted, "tpl-reset", reset);
        org.junit.jupiter.api.Assertions.assertEquals("claude-sonnet-5-5", IncusInstanceBackend.delegateModel(relisted, defs),
                "the build keeps the parent's model");
        assertNull(IncusInstanceBackend.delegateModel(reset, defs), "reset: Claude Code's own default");
        org.junit.jupiter.api.Assertions.assertEquals("claude-sonnet-5-5", IncusInstanceBackend.delegateModel(unlisted, defs));
        org.junit.jupiter.api.Assertions.assertEquals("claude-opus-5-5", IncusInstanceBackend.delegateModel(child, defs));
        org.junit.jupiter.api.Assertions.assertEquals("claude-sonnet-5-5", IncusInstanceBackend.delegateModel(base, defs));
        assertNull(IncusInstanceBackend.delegateModel(plain, defs), "unset: Claude Code's own default");
    }

    /** The effort is folded as the model is: a child that changes only the model keeps its parent's effort (#2934). */
    @Test
    void aTemplatesDelegateEffortIsTheOneItsChainFoldsTo() throws Exception {
        var base = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-base\ntools:\n  - claude: {model: claude-sonnet-5-5, effort: high}\n");
        var child = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-child\nparent: tpl-base\ntools:\n  - claude: {model: claude-opus-5-5}\n");
        var defs = java.util.Map.of("tpl-base", base, "tpl-child", child);
        assertEquals("high", IncusInstanceBackend.delegateEffort(child, defs, "claude"));
        assertEquals("claude-opus-5-5", IncusInstanceBackend.delegateModel(child, defs));
    }

    @Test
    void opencodesDelegateModelNamesItsProvider() throws Exception {
        // The runner reads an ID with a / as provider/model, so a gateway's ID must arrive with its provider.
        var gateway = dev.incusspawn.config.ImageDef.parseYaml(
                "name: tpl-gateway\ntools:\n  - opencode: {provider: gateway, model: zai-org/glm-5-3}\n");
        var bare = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-bare\ntools:\n  - opencode: {model: claude-opus-5-5}\n");
        var unset = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-unset\ntools:\n  - opencode\n");
        var defs = java.util.Map.of("tpl-gateway", gateway, "tpl-bare", bare, "tpl-unset", unset);
        assertEquals("gateway/zai-org/glm-5-3",
                IncusInstanceBackend.delegateModel(gateway, defs, "opencode"));
        assertEquals("anthropic/claude-opus-5-5",
                IncusInstanceBackend.delegateModel(bare, defs, "opencode"), "the default provider, as the build writes it");
        assertNull(IncusInstanceBackend.delegateModel(unset, defs, "opencode"), "unset: the template's own model applies");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(dev.incusspawn.command.IsolatedHome.class)
    void piDelegateModelFollowsTheOpenAiAccountAndInheritedPins() throws Exception {
        var dir = java.nio.file.Files.createDirectories(dev.incusspawn.config.SpawnConfig.configDir());
        java.nio.file.Files.writeString(dir.resolve("config.yaml"), """
                openai:
                  default: plan
                  accounts:
                    plan: { type: chatgpt }
                    work: { apiKey: sk-test }
                """);
        var base = dev.incusspawn.config.ImageDef.parseYaml(
                "name: base\ntools:\n  - pi: {provider: openai, model: chosen}\n");
        var key = dev.incusspawn.config.ImageDef.parseYaml("name: key\nparent: base\naccounts: {openai: work}\n");
        var child = dev.incusspawn.config.ImageDef.parseYaml("name: child\nparent: key\n");
        var defs = java.util.Map.of("base", base, "key", key, "child", child);
        assertEquals("openai-codex/chosen", IncusInstanceBackend.delegateModel(base, defs, "pi"));
        assertEquals("openai/chosen", IncusInstanceBackend.delegateModel(child, defs, "pi"));
    }

    @Test
    void pisDelegateModelNamesItsProvider() throws Exception {
        // Pi's --model without --provider looks under every provider: anthropic/... would leave the gateway.
        var gateway = dev.incusspawn.config.ImageDef.parseYaml(
                "name: tpl-gateway\ntools:\n  - pi: {provider: openrouter, model: anthropic/claude-sonnet-5-5}\n");
        var bare = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-bare\ntools:\n  - pi: {model: claude-opus-5-5}\n");
        // Pi names isx's vertex google-vertex, and would not know vertex/...
        var vertex = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-vertex\ntools:\n  - pi: {provider: vertex, model: gemini-x}\n");
        var defs = java.util.Map.of("tpl-gateway", gateway, "tpl-bare", bare, "tpl-vertex", vertex);
        assertEquals("openrouter/anthropic/claude-sonnet-5-5",
                IncusInstanceBackend.delegateModel(gateway, defs, "pi"));
        assertEquals("anthropic/claude-opus-5-5", IncusInstanceBackend.delegateModel(bare, defs, "pi"));
        assertEquals("google-vertex/gemini-x", IncusInstanceBackend.delegateModel(vertex, defs, "pi"));
    }

    @Test
    void aChildListingTheAgentNamesTheProviderItsChainFoldsTo() throws Exception {
        // As the build folds the chain (BuildToolsTest#aChildsEntryChangesOnlyWhatItWrites): a child
        // writing only the model keeps the parent's provider, and one writing only the provider
        // drops the parent's model, which follows it.
        var parent = dev.incusspawn.config.ImageDef.parseYaml(
                "name: tpl-parent\ntools:\n  - pi: {provider: gateway, model: a}\n  - opencode: {provider: gateway, model: a}\n");
        var child = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n"
                + "  - pi: {model: zai-org/glm-5-3}\n  - opencode: {model: zai-org/glm-5-3}\n");
        var moved = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-moved\nparent: tpl-parent\ntools:\n"
                + "  - pi: {provider: openai}\n  - opencode: {provider: openai}\n");
        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child, "tpl-moved", moved);
        assertEquals("gateway/zai-org/glm-5-3", IncusInstanceBackend.delegateModel(child, defs, "pi"));
        assertEquals("gateway/zai-org/glm-5-3", IncusInstanceBackend.delegateModel(child, defs, "opencode"));
        assertNull(IncusInstanceBackend.delegateModel(moved, defs, "pi"));
        assertNull(IncusInstanceBackend.delegateModel(moved, defs, "opencode"));
    }

    @Test
    void aProbeRunsAsAgentuserWithoutItsLoginShell() {
        var out = new java.io.ByteArrayOutputStream();
        var limit = java.time.Duration.ofSeconds(10);
        backend.probe("dev", "echo hi", out, limit);
        // execProbe: uid 1000, no su -, so the user's profile cannot hang it.
        verify(incus).execProbe("dev", 1000, "/home/agentuser", "echo hi", out, limit);
    }

    @Test
    void aHeldProbeRunsAsAgentuserWithoutItsLoginShell() {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon()
                .instance("dev", "container", "Running", java.util.Map.of()).execOutput("wait for it", "end\n");
        var out = new java.io.ByteArrayOutputStream();
        assertEquals(0, new IncusInstanceBackend(daemon.client(), mock(InstanceLockManager.class))
                .probeHeld("dev", "wait for it", java.io.InputStream.nullInputStream(), out, java.time.Duration.ofSeconds(10)));
        assertEquals("end\n", out.toString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(java.util.List.of(java.util.List.of("sh", "-c", "wait for it")),
                daemon.execs().stream().map(e -> e.command()).toList());
    }

    @Test
    void endingARunNeedsNoLoginShellAndIsTriedAgainWhenItCouldNotAttach() {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon()
                .instance("dev", "container", "Running", java.util.Map.of())
                .execOutput("end it", "")
                .execAttachFails("end it", 1, "Timed out attaching to the instance");
        var ended = new IncusInstanceBackend(daemon.client(), mock(InstanceLockManager.class))
                .endRun("dev", "end it", McpTools.CANCEL_LIMIT);
        assertEquals(0, ended.exitCode(), ended::toString);
        var commands = daemon.execs().stream().map(e -> e.command()).toList();
        var kill = java.util.List.of("sh", "-c", "end it");
        assertEquals(java.util.List.of(kill, kill), commands);
    }

    @Test
    void theMcpListingCarriesEachInstancesStatus() {
        // The per-user task count asks only running instances, from this same listing.
        when(incus.listJsonConfig()).thenReturn(JqValues.parse("""
                [{"name":"mcp-a","status":"Stopped","config":{"%s":"2-200","volatile.x":"y"}},
                 {"name":"plain","status":"Running","config":{}}]""".formatted(Metadata.MCP_SESSION)));
        var listing = backend.mcpInstances();
        assertEquals(java.util.Set.of("mcp-a"), listing.keySet());
        assertEquals("Stopped", listing.get("mcp-a").get(InstanceBackend.STATUS));
        assertEquals("2-200", listing.get("mcp-a").get(Metadata.MCP_SESSION));
        assertEquals(2, listing.get("mcp-a").size(), "only isx's config, and the status");
    }

    @Test
    void aListingThatDoesNotSayReadsAsRunning() {
        when(incus.listJsonConfig()).thenReturn(JqValues.parse("""
                [{"name":"mcp-a","config":{"%s":"2-200"}}]""".formatted(Metadata.MCP_SESSION)));
        var listed = backend.mcpInstances().get("mcp-a");
        assertFalse(listed.containsKey(InstanceBackend.STATUS));
        assertTrue(InstanceBackend.running(listed), "asked, as the fake backend's instances are");
    }

    @Test
    void aPreflightRefusalIsRefusedNotUnavailable() {
        // The user has to act on it (here: free the name), so a client must not retry it as is.
        when(incus.exists("dev")).thenReturn(true);
        var info = new InstanceBackend.TemplateInfo("tpl-a", "", true, false, java.util.List.of(), null, false,
                java.util.Map.of());
        var e = assertThrows(ToolError.class, () -> backend.create(info, "dev", java.util.Map.of(), NetworkMode.FULL));
        assertEquals(ToolError.Code.REFUSED, e.code);
        assertTrue(e.getMessage().contains("already exists"), e.getMessage());
    }

    @Test
    void aStartPrepRefusalIsRefusedNotUnavailable() {
        var locks = mock(InstanceLockManager.class);
        var held = mock(InstanceLockManager.LockHandle.class);
        when(locks.tryAcquire("dev", Metadata.OP_STARTING)).thenReturn(Optional.of(held));
        when(incus.instanceMetadataOrThrow("dev")).thenReturn(io.hyperfoil.tools.jjq.value.JqValues.parse("{}")); // no parent template recorded
        var subject = new IncusInstanceBackend(incus, locks);

        var e = assertThrows(ToolError.class, () -> subject.start("dev"));
        assertEquals(ToolError.Code.REFUSED, e.code);
        assertTrue(e.getMessage().contains("does not record a parent template"), e.getMessage());
    }

    @Test
    void aStartOfAnInstanceThatVanishedIsNotFound() {
        var locks = mock(InstanceLockManager.class);
        var held = mock(InstanceLockManager.LockHandle.class);
        when(locks.tryAcquire("dev", Metadata.OP_STARTING)).thenReturn(Optional.of(held));
        when(incus.instanceMetadataOrThrow("dev")).thenReturn(null);
        var subject = new IncusInstanceBackend(incus, locks);

        var e = assertThrows(ToolError.class, () -> subject.start("dev"));
        assertEquals(ToolError.Code.NOT_FOUND, e.code);
        assertEquals("'dev' does not exist.", e.getMessage());
    }

    @Test
    void aStartIncusFailureRemainsUnavailable() {
        var locks = mock(InstanceLockManager.class);
        var held = mock(InstanceLockManager.LockHandle.class);
        when(locks.tryAcquire("dev", Metadata.OP_STARTING)).thenReturn(Optional.of(held));
        when(incus.instanceMetadataOrThrow("dev")).thenThrow(new IncusException("daemon down"));
        var subject = new IncusInstanceBackend(incus, locks);

        var e = assertThrows(ToolError.class, () -> subject.start("dev"));
        assertEquals(ToolError.Code.UNAVAILABLE, e.code);
        assertTrue(e.getMessage().contains("daemon down"), e.getMessage());
    }
}
