package dev.incusspawn.tui;

import dev.incusspawn.util.UiThread;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Fails every cli test in which the TUI's UI thread reached a seam that blocks (#3359), even when
 * a key handler caught what {@link UiThread#check} threw. Registered for every test class through
 * {@code META-INF/services} and {@code junit-platform.properties}, so a new TUI test is checked
 * without asking for it.
 */
public final class UiThreadReachedExtension implements AfterEachCallback {

    @Override
    public void afterEach(ExtensionContext context) {
        var reached = UiThread.takeReached();
        if (reached.isEmpty()) return;
        var failure = new AssertionError(reached.size() == 1 ? reached.getFirst().getMessage()
                : reached.size() + " blocking calls on the TUI's UI thread, the first: " + reached.getFirst().getMessage(),
                reached.getFirst());
        reached.stream().skip(1).forEach(failure::addSuppressed);
        throw failure;
    }
}
