package dev.incusspawn.lifecycle;

import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * A started branch runs the host halves of its tools (herdr, hc, Rex) beside the shell after it,
 * never before the shell (#3376). {@code create} is done with them when it returns, what they said
 * reported, and a branch that fails never starts them, so its cleanup never races an add.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class BranchHostIntegrationsTest {

    private static final String NAME = "dev-1";
    private static final String ADDED = "Added dev-1 to the fake tool.";

    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicBoolean ran = new AtomicBoolean();
    private final AtomicBoolean waits = new AtomicBoolean();
    private List<HostIntegration> original;
    private java.util.function.BiFunction<IncusClient, dev.incusspawn.incus.BridgeRead, ProxyHealthCheck.Reached> originalHealthCheck;

    @BeforeEach
    void fakeIntegration() {
        original = BranchFlow.hostIntegrations;
        BranchFlow.hostIntegrations = List.of(new Fake());
        originalHealthCheck = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (incus, bridge) -> ProxyHealthCheck.Reached.UNKNOWN;
    }

    @AfterEach
    void restore() {
        release.countDown();
        BranchFlow.hostIntegrations = original;
        BranchFlow.proxyHealthCheck = originalHealthCheck;
    }

    @Test
    void aBranchHasRunItsIntegrationsWhenItReturns() {
        var incus = client(false);
        var preflight = preflight(incus);

        var said = RecordingOutput.during(() -> BranchFlow.create(incus, preflight));

        assertThat(ran).isTrue();
        assertThat(said.events(RecordingOutput.Kind.STEP)).extracting(RecordingOutput.Event::msg).contains(ADDED);
    }

    @Test
    void aBranchThatFailsDoesNotStartItsIntegrations() {
        // The CA's stamp is repaired after the start, and its write is refused
        var incus = client(true);
        doThrow(new IllegalStateException("refused")).when(incus)
                .configSet(eq(NAME), eq(Metadata.CA_FINGERPRINT), anyString());
        var preflight = preflight(incus);

        var said = RecordingOutput.during(() ->
                assertThatThrownBy(() -> BranchFlow.create(incus, preflight)).hasMessageContaining("refused"));

        // Its cleanup then never races an add still in progress
        assertThat(ran).isFalse();
        assertThat(said.events(RecordingOutput.Kind.STEP)).extracting(RecordingOutput.Event::msg).doesNotContain(ADDED);
    }

    /** The shell after a branch does not wait for a slow integration: it is still running when the branch returns. */
    @Test
    void theShellDoesNotWaitForASlowIntegration() throws Exception {
        waits.set(true);
        var incus = client(false);
        var preflight = preflight(incus);
        var watchdog = Thread.ofPlatform().daemon().start(() -> {
            try {
                // Only where the branch waits for the integration, so that run fails rather than hangs
                if (!release.await(10, TimeUnit.SECONDS)) release.countDown();
            } catch (InterruptedException e) {
                release.countDown();
            }
        });
        var recorder = new RecordingOutput();
        BranchFlow.Created created;
        try (var bound = dev.incusspawn.util.BuildOutput.bind(recorder)) {
            created = BranchFlow.createHoldingIntegrations(incus, preflight);
        }
        var doneOnReturn = created.integrations().isDone();
        release.countDown();
        watchdog.join();
        created.integrations().finish(recorder);

        assertThat(doneOnReturn).as("the integration had already run when the branch returned").isFalse();
        assertThat(ran).isTrue();
        assertThat(recorder.events(RecordingOutput.Kind.STEP)).extracting(RecordingOutput.Event::msg).contains(ADDED);
    }

    /** A host integration that reports one step, after {@link #release} when it {@link #waits}. */
    private final class Fake implements HostIntegration {
        @Override
        public java.nio.file.Path records() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String tool() {
            return "fake";
        }

        @Override
        public boolean done(String name) {
            return ran.get();
        }

        @Override
        public void started(IncusClient incus, InstanceName name, JqValue instance, Output out) {
            try {
                if (waits.get() && !release.await(10, TimeUnit.SECONDS)) throw new AssertionError("never released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ran.set(true);
            out.step(ADDED);
        }

        @Override
        public String shownName() {
            return "the fake tool";
        }

        @Override
        public Removal removal(InstanceName name, Output out) {
            return Removal.NOTHING_TO_REMOVE;
        }

        @Override
        public boolean registered(String name) {
            return ran.get();
        }
    }

    private static BranchFlow.Preflight preflight(IncusClient incus) {
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        return BranchFlow.preflight(incus, request, Map.of());
    }

    /** A source that installs the fake tool, its CA stamp current, or stale for a repair. */
    private static IncusClient client(boolean staleCa) {
        var stamp = CertificateAuthority.collectTrustAnchors();
        var tools = new LinkedHashMap<String, ToolDef>();
        var tool = new ToolDef();
        tool.setName("fake");
        tools.put("fake", tool);
        var daemon = new FakeIncusDaemon().container("dev-0", Map.of(Metadata.PROFILE, "tpl-dev",
                Metadata.CA_FINGERPRINT, staleCa ? stamp.caFingerprint() + "+pending" : stamp.stamp(),
                Metadata.BUILD_SOURCE, new BuildSource(Map.of(), tools, null, null).toJson())).servesExecs();
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), any(), anyMap(), any(String[].class));
        return incus;
    }
}
