package dev.incusspawn;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalText;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Build-time platform constants.
 * <p>
 * Separated from {@link Environment} (which is {@code --initialize-at-run-time} for
 * {@code user.home}) so GraalVM evaluates these at native-image build time, constant-folds
 * the results, and eliminates dead platform branches across all 50+ call sites.
 */
public final class Platform {

    private Platform() {}

    // One line: scripts/macos-role-build.sh replaces it whole
    private static final String OS_NAME = osName(System.getProperty("os.name"), Path.of("/proc/sys/kernel/ostype"), Path.of("/System/Library/CoreServices/SystemVersion.plist"));
    // Primitive booleans, not String.contains() at call sites: GraalVM points-to analysis
    // constant-folds static final booleans and prunes dead platform branches and classes.
    private static final boolean IS_MAC_OS = OS_NAME.contains("mac");
    private static final boolean IS_LINUX = OS_NAME.contains("linux");

    /**
     * The OS isx runs on, lower case: {@code os.name}, unless it claims macOS. A JVM takes
     * {@code os.name} from its command line ({@code -Dos.name}, {@code JAVA_TOOL_OPTIONS}), and
     * that must not put a released isx in macOS's role elsewhere, where the proxy identifies a
     * caller by its credential proof without its address (#1800). So the claim stands only on a
     * host with macOS's own {@code SystemVersion.plist}: a Linux kernel makes it Linux, and with
     * neither isx refuses to start, since half the code would run as Linux and half as nothing.
     * A native image reads none of this when it runs: this class is initialized when the image
     * is built, and {@code PlatformRoleFeature} fails a build whose role is not its target's.
     */
    static String osName(String property, Path linuxOsType, Path macOsVersion) {
        var named = property.toLowerCase(Locale.ROOT);
        // Only a claim of macOS is worth checking, so Linux and macOS starts read little or nothing
        if (!named.contains("mac")) return named;
        try {
            if (Files.readString(linuxOsType).strip().equals("Linux")) return "linux";
        } catch (IOException | RuntimeException notLinux) {
            // No such file is every other OS.
        }
        if (Files.isRegularFile(macOsVersion)) return named;
        throw new IllegalStateException("os.name says '" + property + "', but this host is neither macOS ("
                + macOsVersion + " is missing) nor Linux: isx refuses to guess its platform role");
    }

    public static boolean isMacOS() {
        return IS_MAC_OS;
    }

    public static boolean isLinux() {
        return IS_LINUX;
    }

    /**
     * The computer isx is installed on, as text a person reads: "this Mac", else "this computer",
     * never "host" (#2528).
     */
    public static String thisComputer() {
        return WORDED_AS.orElse(computer(isMacOS()));
    }

    /** The wording {@link #wordedAs} gives this thread, which only {@link #thisComputer()} reads. */
    private static final ScopedValue<String> WORDED_AS = ScopedValue.newInstance();

    /**
     * Runs {@code body} with {@link #thisComputer()} worded as macOS's or as Linux's, so a test
     * shows a Mac's text on Linux, and the reverse (#2588). Only the word: {@link #isMacOS()},
     * which decides what isx does, stays this OS's, and nothing outside {@code body} sees it.
     */
    public static <T, X extends Throwable> T wordedAs(boolean macOs, ScopedValue.CallableOp<T, X> body) throws X {
        return ScopedValue.where(WORDED_AS, computer(macOs)).call(body);
    }

    private static String computer(boolean macOs) {
        return macOs ? "this Mac" : "this computer";
    }

    /**
     * Best-effort desktop notification. Fire-and-forget: failures are silently ignored.
     * Uses {@code osascript} on macOS, {@code notify-send} on Linux.
     */
    public static void sendNotification(String title, String message) {
        List<String> command;
        if (isMacOS()) {
            var script = "display notification " + osascriptQuote(message)
                    + " with title " + osascriptQuote(title)
                    + " sound name \"Ping\"";
            command = List.of("osascript", "-e", script);
        } else if (isLinux()) {
            command = List.of("notify-send", "--app-name=isx", "--urgency=critical", title, message);
        } else {
            return;
        }
        try (var notifier = Subprocess.launch(command).noInput().discard().start()) {
            notifier.detach("a notification is shown, never waited for");
        } catch (IOException e) {
            BuildOutput.warn(TerminalText.format("Desktop notification failed: %s", TerminalText.line(e.getMessage())));
        }
    }

    private static String osascriptQuote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** How long {@link #openUrl} waits for the opener's exit code before trusting it launched the browser. */
    private static final Duration OPENER_ANSWER = Duration.ofSeconds(3);

    /**
     * Best-effort open of a URL in the host's default browser via the platform opener
     * ({@code open} on macOS, {@code xdg-open} on Linux). A missing opener yields false.
     *
     * <p>Both openers are fire-and-forget launchers: they normally hand the URL to the browser
     * and exit promptly. If the opener exits within a short window we trust its exit code. But
     * some {@code xdg-open} setups block until the spawned handler exits — so once it is still
     * running past that window we assume the launch succeeded and leave it alone, rather than
     * force-killing a browser that did open and falsely reporting failure.
     */
    public static boolean openUrl(String url) {
        String opener = isMacOS() ? "open" : isLinux() ? "xdg-open" : null;
        if (opener == null) {
            return false;
        }
        try (var p = Subprocess.launch(List.of(opener, url)).noInput().discard().start()) {
            var exit = p.exitWithin(OPENER_ANSWER);
            if (exit.isPresent()) return exit.getAsInt() == 0;
            // Still running, or interrupted while it ran: some xdg-open setups wait on the browser they
            // opened, which is its descendant, so stopping the opener would close the person's browser
            p.detach("some xdg-open setups wait until the browser they opened exits");
            // Interrupted: it did not say in time whether it opened
            return !Thread.currentThread().isInterrupted();
        } catch (IOException e) {
            return false;
        }
    }

    // Letters, digits, '.', '-' and '_' after a letter or digit, so a value never reads as an option of open(1).
    private static final Pattern MAC_BUNDLE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,154}");
    private static final Duration ACTIVATE_LIMIT = Duration.ofSeconds(3);
    private static final int LSAPPINFO_LIMIT = 4096;

    /** Whether {@code id} has the shape of a macOS bundle identifier, such as {@code com.jetbrains.gateway}. */
    public static boolean isMacBundleId(String id) {
        return id != null && MAC_BUNDLE_ID.matcher(id).matches();
    }

    // After the URL opened: the app takes from under a second to several to show its window.
    private static final List<Duration> ACTIVATE_AT = List.of(
            Duration.ofMillis(400), Duration.ofMillis(1500), Duration.ofMillis(3000));

    /**
     * Brings a macOS app to the front, by bundle identifier, starting it when it is not running.
     * An app that receives a URL from another app, as JetBrains Gateway does from Toolbox, shows
     * its window without becoming the active app, so the window stays behind the terminal.
     * False off macOS, for a value that is no bundle identifier, and when {@code open} fails.
     */
    public static boolean bringMacAppToFront(String bundleId) {
        if (!isMacOS() || !isMacBundleId(bundleId)) {
            return false;
        }
        return Subprocess.command(List.of("open", "-b", bundleId))
                .timeout(ACTIVATE_LIMIT).noInput().discard().run()
                instanceof Subprocess.Outcome.Exited e && e.code() == 0;
    }

    // The attempts still under way, so a command that exits right after the URL opened can wait for them.
    private static final Set<Thread> ACTIVATING = ConcurrentHashMap.newKeySet();

    /**
     * {@link #bringMacAppToFront} a few times over the seconds after a URL was handed to the app,
     * without making the caller wait: the app shows its window some time after it got the URL,
     * and one attempt made before then may leave that window behind. The app in front is read
     * once before the first attempt, and the attempts stop as soon as the app in front is the
     * target or any app other than that first one, so a switch the person made is never undone.
     * They end with the isx process; {@link #awaitMacAppsToFront} waits for them.
     */
    public static void bringMacAppToFrontSoon(String bundleId) {
        if (!isMacOS() || !isMacBundleId(bundleId)) {
            return;
        }
        var thread = Thread.ofPlatform().daemon().name("isx-activate-app").unstarted(() -> {
            try {
                var before = frontMacApp();
                var waited = Duration.ZERO;
                for (var at : ACTIVATE_AT) {
                    try {
                        Thread.sleep(at.minus(waited));
                    } catch (InterruptedException e) {
                        return;
                    }
                    waited = at;
                    if (!shouldBringForward(before, frontMacApp(), bundleId)) {
                        return;
                    }
                    bringMacAppToFront(bundleId);
                }
            } finally {
                ACTIVATING.remove(Thread.currentThread());
            }
        });
        ACTIVATING.add(thread);
        thread.start();
    }

    /**
     * Waits, up to {@code limit}, for the attempts {@link #bringMacAppToFrontSoon} started, for a
     * command that would otherwise exit before they run, such as {@code isx run} without a terminal.
     */
    public static void awaitMacAppsToFront(Duration limit) {
        if (!isMacOS()) return;
        var deadline = System.nanoTime() + limit.toNanos();
        for (var thread : List.copyOf(ACTIVATING)) {
            var left = deadline - System.nanoTime();
            if (left <= 0) {
                return;
            }
            try {
                thread.join(Duration.ofNanos(left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Whether to bring {@code target} forward, given the bundle identifier of the app in front
     * before the first attempt and now (null when it could not be read): not when the target is
     * already in front, and not when the person switched to another app since. When either
     * reading failed, the attempt is made.
     */
    static boolean shouldBringForward(String before, String now, String target) {
        if (now == null) {
            return true;
        }
        return !now.equals(target) && (before == null || now.equals(before));
    }

    /** The bundle identifier of the frontmost macOS app, or null when that cannot be read. */
    private static String frontMacApp() {
        var front = lsappinfo(List.of("lsappinfo", "front"));
        if (front == null || front.isBlank()) {
            return null;
        }
        var info = lsappinfo(List.of("lsappinfo", "info", "-only", "bundleid", front.strip()));
        return info == null ? null : bundleIdIn(info);
    }

    // Older macOS prints "CFBundleIdentifier"="<id>"; macOS 27.2 prints an info block with bundleID="<id>".
    private static final Pattern LSAPPINFO_BUNDLE_ID = Pattern.compile("(?:\"CFBundleIdentifier\"|\\bbundleID)=\"([^\"]+)\"");

    /**
     * The identifier {@code lsappinfo info -only bundleid} printed, as {@code "CFBundleIdentifier"="<id>"}
     * or {@code bundleID="<id>"}, or null.
     */
    static String bundleIdIn(String lsappinfoOutput) {
        var m = LSAPPINFO_BUNDLE_ID.matcher(lsappinfoOutput);
        return m.find() ? m.group(1) : null;
    }

    private static String lsappinfo(List<String> command) {
        return Subprocess.command(command).timeout(ACTIVATE_LIMIT).noInput().capture(LSAPPINFO_LIMIT, 0).run()
                instanceof Subprocess.Outcome.Exited e && e.code() == 0 ? e.out().stdout().forParsing() : null;
    }
}
