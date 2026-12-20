package dev.incusspawn.tailscale;

import dev.incusspawn.tailscale.LocalApiClient.Endpoint;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * The standalone (non App Store) macOS {@code Tailscale.app}: its system extension serves the
 * LocalAPI on a loopback port, which it names in {@code /Library/Tailscale}, as Tailscale's own CLI
 * finds it (design/proxy.md "The host's Tailscale").
 *
 * <p>{@code ipnport} is a symbolic link whose target is the port, and {@code sameuserproof-<port>}
 * holds the token the LocalAPI wants, readable by root and this Mac's administrators alone. For the
 * other users the app publishes {@code sameuserproof-ro-<port>}, whose token gets every answer isx
 * asks for except the certificate. All are read again for each request, since the port moves when
 * the extension restarts; the token is kept in memory only for that request.
 */
final class StandaloneApp {

    /** Where the standalone app's system extension names its LocalAPI. */
    static final Path DIR = Path.of("/Library/Tailscale");

    // A port, or a token of a few dozen characters: anything longer is not the app's.
    private static final int MAX_FILE = 1024;
    // How long Tailscale's own CLI waits for the app's port before it asks the socket.
    private static final Duration PORT_CHECK = Duration.ofSeconds(1);

    private StandaloneApp() {}

    /**
     * Whether this Mac has the standalone app: {@code app} is installed without the App Store's
     * receipt. Files a removed app left in {@code /Library/Tailscale} are not enough, or isx would
     * send their old token to whatever holds that port now.
     */
    static boolean isInstalled(Path app) {
        return Files.isDirectory(app) && !AppStoreCliClient.isAppStoreBuild(app);
    }

    /**
     * The client of {@code app}, which is looked for again before each request sends a token. A
     * tailscaled at the first of {@code sockets} is asked instead when no app is there, and whenever
     * the app's files cannot be read or its port takes no connection, as Tailscale's own CLI falls
     * back to its socket (its {@code safesocket.portAndTokenFromSameUserProof}).
     */
    static LocalApiClient client(Path app, Path dir, List<Path> sockets) {
        return new LocalApiClient(() -> {
            if (!Files.isDirectory(app)) return LocalApiClient.firstSocket(sockets);
            if (!isInstalled(app)) {
                // The App Store build arrived after this client was made, which the proxy does once at its start;
                // only a new one reads it through its CLI.
                return socketOr(sockets, new TailscaleUnavailable(Reason.UNREACHABLE,
                        "the App Store Tailscale.app was installed after the isx proxy started:"
                                + " run isx proxy restart to read it"));
            }
            Endpoint appEndpoint;
            try {
                appEndpoint = locate(dir);
            } catch (TailscaleUnavailable notReadable) {
                return socketOr(sockets, notReadable);
            }
            // Only with a socket to fall back to is the port tried first, so a Mac with the app alone pays nothing.
            if (sockets.stream().anyMatch(Files::exists) && !takesConnections(appEndpoint)) {
                return socketOr(sockets, new TailscaleUnavailable(Reason.UNREACHABLE,
                        appEndpoint.where() + " takes no connection: the Tailscale app is not running"));
            }
            return appEndpoint;
        }, LocalApiClient.QUICK, LocalApiClient.ISSUE);
    }

    /** The first of {@code sockets} present, or {@code appFailure} when none is. */
    private static Endpoint socketOr(List<Path> sockets, TailscaleUnavailable appFailure) throws TailscaleUnavailable {
        try {
            return LocalApiClient.firstSocket(sockets);
        } catch (TailscaleUnavailable noSocket) {
            throw appFailure;
        }
    }

    /** Whether something accepts a connection on the app's port within a second, as Tailscale's checkMacsysPort asks. */
    private static boolean takesConnections(Endpoint endpoint) {
        try (var probe = new Socket()) {
            probe.connect(endpoint.address(), (int) PORT_CHECK.toMillis());
            return true;
        } catch (IOException e) {
            return false;
        }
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
        var readOnly = false;
        try {
            token = read(proof).strip();
        } catch (AccessDeniedException e) {
            token = readOnlyToken(dir, port, unreadable(proof, e));
            readOnly = true;
        } catch (NoSuchFileException e) {
            throw new TailscaleUnavailable(Reason.UNREACHABLE, proof + " is missing", e);
        } catch (IOException e) {
            throw unreadable(proof, e);
        }
        if (token.isEmpty()) throw new TailscaleUnavailable(Reason.FAILED, proof + " is empty");
        return Endpoint.loopback(port, token, readOnly);
    }

    /** The token for users who are no administrators, or {@code denied} where the app predates it. */
    private static String readOnlyToken(Path dir, int port, TailscaleUnavailable denied) throws TailscaleUnavailable {
        try {
            return read(dir.resolve("sameuserproof-ro-" + port)).strip();
        } catch (IOException e) {
            denied.addSuppressed(e);
            throw denied;
        }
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
