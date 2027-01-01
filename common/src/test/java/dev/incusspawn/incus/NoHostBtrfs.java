package dev.incusspawn.incus;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Keeps every test JVM of the three modules off the btrfs filesystem of the machine it runs on
 * (#3917): a fake daemon's pool is named like a real one, so the TUI under test read the host's
 * quota flag and could start a rescan there. Every pool reads as one whose accounting is unknown,
 * and no {@code sudo btrfs} runs. Registered as {@code NoProxySignals} is, in
 * {@code META-INF/services} of the common test-jar. A test that needs a status swaps in its own.
 * The filesystem's ID is still the host's: it never changes, and {@code InitNoSudoTest} compares
 * isx's reading of it with the init script's.
 */
public final class NoHostBtrfs implements LauncherSessionListener {

    /** What isx itself reads and runs, kept from before any test replaced it. */
    private static final Function<String, BtrfsUsage.QgroupStatus> HOST_STATUS = BtrfsUsage.statusSource;
    private static final BtrfsUsage.HostCommand HOST_COMMAND = BtrfsUsage.hostCommand;

    private static final Set<String> KEPT_FROM_HOST = ConcurrentHashMap.newKeySet();

    /** The pools whose status, and the commands, that tests asked for and the host was not. */
    public static Set<String> keptFromHost() {
        return Set.copyOf(KEPT_FROM_HOST);
    }

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        if (System.getenv("ISX_TEST_ISOLATED") != null) keepFromHost();
    }

    private static void keepFromHost() {
        BtrfsUsage.statusSource = pool -> {
            if (pool != null) KEPT_FROM_HOST.add(pool);
            return BtrfsUsage.QgroupStatus.UNAVAILABLE;
        };
        BtrfsUsage.hostCommand = (cmd, limit, input) -> {
            KEPT_FROM_HOST.add(String.join(" ", cmd));
            return null;
        };
    }

    /**
     * Gives one test class the host's btrfs back while it runs, its {@code @AfterAll} included: a
     * live test that deletes real instances ({@link LiveIncus}) has isx prepare and settle the
     * pool's accounting as it does for a person.
     */
    static final class Lifted implements BeforeAllCallback, AfterAllCallback {
        @Override
        public void beforeAll(ExtensionContext context) {
            BtrfsUsage.statusSource = HOST_STATUS;
            BtrfsUsage.hostCommand = HOST_COMMAND;
        }

        @Override
        public void afterAll(ExtensionContext context) {
            if (System.getenv("ISX_TEST_ISOLATED") != null) keepFromHost();
        }
    }
}
