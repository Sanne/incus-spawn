package dev.incusspawn.command;

import dev.incusspawn.proxy.NoProxySignals;
import dev.incusspawn.proxy.ProxyService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A test class that does not ask for {@link IsolatedHome}, as this one does not, still never
 * signals the machine's proxy (#3864). Here rather than in common, so it also shows that the
 * common test-jar carries {@link NoProxySignals} to the modules using it.
 */
class ProxySignalGateTest {

    @Test
    void aTestWithoutAStandInSendsNoSignal() {
        var before = NoProxySignals.stopped();
        ProxyService.signalAccountRefresh();
        assertEquals(before + 1, NoProxySignals.stopped());
    }
}
