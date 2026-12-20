package dev.incusspawn.tailscale;

import dev.incusspawn.tailscale.LocalApiClient.Endpoint;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * The standalone (non App Store) macOS {@code Tailscale.app}: its system extension serves the
 * LocalAPI on a loopback port, which it names in {@code /Library/Tailscale}, as Tailscale's own CLI
 * finds it (design/proxy.md "The host's Tailscale").
 *
 * <p>{@code ipnport} is a symbolic link whose target is the port, and {@code sameuserproof-<port>}
 * holds the token the LocalAPI wants. Both are read again for each request, since the port moves
 * when the extension restarts; the token is kept in memory only for that request.
 */
final class StandaloneApp {

    /** Where the standalone app's system extension names its LocalAPI. */
    static final Path DIR = Path.of("/Library/Tailscale");

    // A port, or a token of a few dozen characters: anything longer is not the app's.
    private static final int MAX_FILE = 1024;

    private StandaloneApp() {}

    /**
     * Whether this Mac has the standalone app: its LocalAPI is named in {@code dir}, or {@code app}
     * is installed without the App Store's receipt (its extension has not run yet).
     */
    static boolean isInstalled(Path app, Path dir) {
        return Files.exists(dir.resolve("ipnport"), LinkOption.NOFOLLOW_LINKS)
                || (Files.isDirectory(app) && !AppStoreCliClient.isAppStoreBuild(app));
    }

    static LocalApiClient client(Path dir) {
        // No step is known that lets a user read a certificate the app refused, as Linux's --operator does.
        return new LocalApiClient(() -> locate(dir), null, LocalApiClient.QUICK, LocalApiClient.ISSUE);
    }

    /** The loopback port and token {@code dir} names now. */
    static Endpoint locate(Path dir) throws TailscaleUnavailable {
        var ipnport = dir.resolve("ipnport");
        String portText;
        try {
            portText = Files.isSymbolicLink(ipnport) ? Files.readSymbolicLink(ipnport).toString() : read(ipnport);
        } catch (NoSuchFileException e) {
            throw new TailscaleUnavailable(Reason.NOT_INSTALLED, ipnport + " is missing: the Tailscale app has not started", e);
        } catch (IOException e) {
            throw unreadable(ipnport, e);
        }
        int port = port(portText.strip());
        if (port < 0) throw new TailscaleUnavailable(Reason.FAILED, ipnport + " names no port");
        var proof = dir.resolve("sameuserproof-" + port);
        String token;
        try {
            token = read(proof).strip();
        } catch (NoSuchFileException e) {
            throw new TailscaleUnavailable(Reason.UNREACHABLE, proof + " is missing", e);
        } catch (IOException e) {
            throw unreadable(proof, e);
        }
        if (token.isEmpty()) throw new TailscaleUnavailable(Reason.FAILED, proof + " is empty");
        return Endpoint.loopback(port, token);
    }

    /** A port number of 1 to 65535 in digits alone, or -1. */
    private static int port(String text) {
        if (text.isEmpty() || text.length() > 5 || !text.chars().allMatch(c -> c >= '0' && c <= '9')) return -1;
        int port = Integer.parseInt(text);
        return port >= 1 && port <= 65535 ? port : -1;
    }

    private static String read(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            var bytes = in.readNBytes(MAX_FILE + 1);
            if (bytes.length > MAX_FILE) throw new IOException("longer than " + MAX_FILE + " bytes");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static TailscaleUnavailable unreadable(Path file, IOException e) {
        var why = e instanceof AccessDeniedException ? "permission denied" : e.getMessage();
        return new TailscaleUnavailable(Reason.FAILED, "isx could not read " + file + ": " + why, e);
    }
}
