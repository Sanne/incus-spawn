package dev.incusspawn;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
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
        try {
            ProcessBuilder pb;
            if (isMacOS()) {
                var script = "display notification " + osascriptQuote(message)
                        + " with title " + osascriptQuote(title)
                        + " sound name \"Ping\"";
                pb = new ProcessBuilder("osascript", "-e", script);
            } else if (isLinux()) {
                pb = new ProcessBuilder("notify-send", "--app-name=isx", "--urgency=critical", title, message);
            } else {
                return;
            }
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            pb.start();
        } catch (IOException e) {
            BuildOutput.warn("Desktop notification failed: " + e.getMessage());
        }
    }

    private static String osascriptQuote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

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
        try {
            var pb = new ProcessBuilder(opener, url);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            var p = pb.start();
            if (p.waitFor(3, TimeUnit.SECONDS)) {
                return p.exitValue() == 0;
            }
            // Still running: the handler launched but the opener is blocking on it. Treat as success.
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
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

    /**
     * {@link #bringMacAppToFront} a few times over the seconds after a URL was handed to the app,
     * without making the caller wait: the app shows its window some time after it got the URL,
     * and one attempt made before then may leave that window behind. Stops at the first attempt
     * that finds the app already in front, and ends with the isx process.
     */
    public static void bringMacAppToFrontSoon(String bundleId) {
        if (!isMacOS() || !isMacBundleId(bundleId)) {
            return;
        }
        Thread.ofPlatform().daemon().name("isx-activate-app").start(() -> {
            var waited = Duration.ZERO;
            for (var at : ACTIVATE_AT) {
                try {
                    Thread.sleep(at.minus(waited));
                } catch (InterruptedException e) {
                    return;
                }
                waited = at;
                // In front once is enough: a later attempt would take the screen back from
                // whatever the person switched to since.
                if (isMacAppInFront(bundleId)) {
                    return;
                }
                bringMacAppToFront(bundleId);
            }
        });
    }

    /** Whether the frontmost macOS app has this bundle identifier; false when that cannot be read. */
    static boolean isMacAppInFront(String bundleId) {
        var front = lsappinfo(List.of("lsappinfo", "front"));
        if (front == null || front.isBlank()) {
            return false;
        }
        var info = lsappinfo(List.of("lsappinfo", "info", "-only", "bundleid", front.strip()));
        return info != null && namesBundleId(info, bundleId);
    }

    /** Whether {@code lsappinfo info -only bundleid} printed this identifier, as {@code "CFBundleIdentifier"="<id>"}. */
    public static boolean namesBundleId(String lsappinfoOutput, String bundleId) {
        return lsappinfoOutput.contains("=\"" + bundleId + "\"");
    }

    private static String lsappinfo(List<String> command) {
        return Subprocess.command(command).timeout(ACTIVATE_LIMIT).noInput().capture(LSAPPINFO_LIMIT, 0).run()
                instanceof Subprocess.Outcome.Exited e && e.code() == 0 ? e.out().stdout() : null;
    }
}
