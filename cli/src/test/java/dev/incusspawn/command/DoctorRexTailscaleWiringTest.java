package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tailscale.TailscaleCaller;
import dev.incusspawn.tailscale.TailscaleCertificate;
import dev.incusspawn.tailscale.TailscaleClient;
import dev.incusspawn.tailscale.TailscaleStatus;
import dev.incusspawn.tailscale.TailscaleUnavailable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** isx doctor asks the host's Tailscale only where its Rex check can speak (#3423). */
@ExtendWith(IsolatedHome.class)
class DoctorRexTailscaleWiringTest {

    private static final String REX_BUILD = "{\"tools\":{\"rex\":{\"name\":\"rex\",\"packages\":[\"socat\"]}}}";

    /** Counts every question, and answers that tailscaled did not. */
    private static final class Counting implements TailscaleClient {
        final AtomicInteger asked = new AtomicInteger();

        @Override public TailscaleStatus status() throws TailscaleUnavailable {
            asked.incrementAndGet();
            throw new TailscaleUnavailable(TailscaleUnavailable.Reason.UNREACHABLE, "no answer within 5 s");
        }
        @Override public Optional<TailscaleCaller> whois(InetAddress a) { asked.incrementAndGet(); return Optional.empty(); }
        @Override public CertState certState(String d) { asked.incrementAndGet(); return CertState.UNKNOWN; }
        @Override public TailscaleCertificate certificate(String d) { throw new AssertionError("doctor never asks for the certificate"); }
    }

    private static DoctorCommand doctor(FakeIncusDaemon daemon, TailscaleClient tailscale) {
        var incus = daemon.client();
        return new DoctorCommand() {
            @Override IncusClient incus() { return incus; }
            @Override TailscaleClient tailscale() { return tailscale; }
        };
    }

    @Test
    void underAutoAHostWithoutARexInstanceAsksTailscaleNothing() throws Exception {
        IsolatedHome.seed("rex:\n  tailscale: auto\n");
        var tailscale = new Counting();
        var daemon = new FakeIncusDaemon().instance("plain", "container", "Running",
                Map.of(Metadata.STATIC_IP, "10.1.2.5"));
        assertEquals(List.of(), doctor(daemon, tailscale).checkRexTailscale());
        assertEquals(0, tailscale.asked.get());
    }

    @Test
    void aRexInstanceUnderAutoGetsTheLine() throws Exception {
        IsolatedHome.seed("rex:\n  tailscale: auto\n");
        var tailscale = new Counting();
        var daemon = new FakeIncusDaemon().instance("rex-1", "container", "Stopped",
                Map.of(Metadata.STATIC_IP, "10.1.2.5", Metadata.BUILD_SOURCE, REX_BUILD));
        var findings = doctor(daemon, tailscale).checkRexTailscale();
        assertEquals(RexTailscaleCheck.LABEL, findings.getFirst().label(), findings.toString());
        assertEquals(DoctorCommand.Status.NOTE, findings.getFirst().status());
    }

    @Test
    void trueSpeaksWithoutAnyRexInstance() throws Exception {
        IsolatedHome.seed("rex:\n  tailscale: true\n");
        var tailscale = new Counting();
        var findings = doctor(new FakeIncusDaemon(), tailscale).checkRexTailscale();
        assertEquals(1, findings.size(), findings.toString());
        assertEquals(DoctorCommand.Status.WARN, findings.getFirst().status());
        assertTrue(findings.getFirst().detail().contains("did not answer"), findings.getFirst().detail());
    }

    @Test
    void falseAsksTailscaleNothing() throws Exception {
        IsolatedHome.seed("rex:\n  tailscale: false\n");
        var tailscale = new Counting();
        var daemon = new FakeIncusDaemon().instance("rex-1", "container", "Running",
                Map.of(Metadata.STATIC_IP, "10.1.2.5", Metadata.BUILD_SOURCE, REX_BUILD));
        assertEquals(List.of(), doctor(daemon, tailscale).checkRexTailscale());
        assertEquals(0, tailscale.asked.get());
    }
}
