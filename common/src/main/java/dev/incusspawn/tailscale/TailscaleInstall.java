package dev.incusspawn.tailscale;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/**
 * Whether Tailscale is installed on the host, read from its files alone: a client finds no
 * LocalAPI both where Tailscale is missing and where it is installed but not running, since
 * tailscaled's socket goes away when it stops and the standalone app names no port until it
 * starts. {@code isx doctor} tells the two apart with this (#3423).
 */
public final class TailscaleInstall {

    /** What is installed, each with its own way to start it. */
    public enum Kind {
        /** None of Tailscale's files is there. */
        NONE,
        /** tailscaled's binary or systemd unit, on Linux. */
        DAEMON,
        /** {@code Tailscale.app}, the App Store build or the standalone one. */
        MAC_APP,
        /** Homebrew's tailscaled on a Mac. */
        HOMEBREW
    }

    /** Where Linux packages and Tailscale's own install script put tailscaled and its unit. */
    static final List<Path> LINUX_DAEMON = List.of(
            Path.of("/usr/sbin/tailscaled"), Path.of("/usr/bin/tailscaled"),
            Path.of("/usr/local/sbin/tailscaled"), Path.of("/usr/local/bin/tailscaled"),
            Path.of("/usr/lib/systemd/system/tailscaled.service"), Path.of("/lib/systemd/system/tailscaled.service"),
            Path.of("/etc/systemd/system/tailscaled.service"));

    /** Where Homebrew puts tailscaled, on Apple Silicon and on Intel. */
    static final List<Path> HOMEBREW_DAEMON = List.of(
            Path.of("/opt/homebrew/bin/tailscaled"), Path.of("/usr/local/bin/tailscaled"));

    private TailscaleInstall() {}

    /** What this host has installed. */
    public static Kind onHost(boolean macOS) {
        return find(macOS, Files::exists);
    }

    /** What is installed, where {@code present} says which paths exist. */
    static Kind find(boolean macOS, Predicate<Path> present) {
        if (macOS) {
            if (present.test(AppStoreCliClient.APP)) return Kind.MAC_APP;
            return HOMEBREW_DAEMON.stream().anyMatch(present) ? Kind.HOMEBREW : Kind.NONE;
        }
        return LINUX_DAEMON.stream().anyMatch(present) ? Kind.DAEMON : Kind.NONE;
    }
}
