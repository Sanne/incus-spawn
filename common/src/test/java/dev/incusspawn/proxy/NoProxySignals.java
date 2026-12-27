package dev.incusspawn.proxy;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps every test JVM of the three modules from signalling the isx proxy the machine runs (#3864):
 * {@code META-INF/services} of the common test-jar registers it, so no test class asks for it.
 * {@code TempHome} and {@code IsolatedHome} still swap in a counter of their own per test.
 * The integration tests failsafe runs, without the variable, signal as isx does.
 */
public final class NoProxySignals implements LauncherSessionListener {

    private static final AtomicInteger STOPPED = new AtomicInteger();

    /** How many signals of tests without a stand-in of their own were not sent. */
    public static int stopped() {
        return STOPPED.get();
    }

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        if (System.getenv("ISX_TEST_ISOLATED") == null) return;
        ProxyService.replaceAccountRefreshSignal(STOPPED::incrementAndGet);
    }
}
