package dev.incusspawn.tailscale;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.TransportTimer;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolFamily;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The host's Tailscale through tailscaled's LocalAPI, as its {@code tailscale} CLI reaches it: on
 * Linux and for Homebrew's tailscaled on macOS at its Unix socket, for the standalone macOS
 * {@code Tailscale.app} on a loopback port with a token ({@link StandaloneApp}).
 *
 * <p>Each request is one connection, sent as HTTP/1.0 so tailscaled answers unchunked and closes.
 * At a socket, status and whois are open to every local user; a certificate is open only to root
 * (on macOS, also to the administrators) and to the user {@code tailscale set --operator} named.
 */
final class LocalApiClient implements TailscaleClient {

    /** Where tailscaled listens on Linux, the first one present wins. */
    static final List<Path> LINUX_SOCKETS = List.of(
            Path.of("/run/tailscale/tailscaled.sock"),
            Path.of("/var/run/tailscale/tailscaled.sock"));

    /** Where Homebrew's tailscaled listens on macOS, run as root by {@code sudo brew services start tailscale}. */
    static final List<Path> HOMEBREW_SOCKETS = List.of(Path.of("/var/run/tailscaled.socket"));

    // The Host header tailscaled requires of a LocalAPI request (apitype.LocalAPIHost).
    private static final String HOST = "local-tailscaled.sock";
    // A status, a whois and a cert-status come straight from memory.
    static final Duration QUICK = Duration.ofSeconds(5);
    // Issuing a certificate runs an ACME exchange with Let's Encrypt.
    static final Duration ISSUE = Duration.ofMinutes(2);
    // Far above any answer isx asks for (status without peers, one certificate chain).
    private static final int MAX_RESPONSE = 4 * 1024 * 1024;

    // What tailscaled at a socket wants before it hands a certificate to a user other than root.
    private static final String OPERATOR_CERT_PERMISSION = "run: sudo tailscale set --operator=$USER";

    /**
     * Where a LocalAPI answers, named for a message, and the token it wants as the password of
     * HTTP Basic authentication, or null for none; {@code readOnly} when that token is the
     * standalone app's read-only one, which gets no certificate.
     */
    record Endpoint(ProtocolFamily family, SocketAddress address, String where, String token, boolean readOnly) {
        static Endpoint unix(Path socket) {
            return new Endpoint(StandardProtocolFamily.UNIX, UnixDomainSocketAddress.of(socket), socket.toString(), null, false);
        }

        static Endpoint loopback(int port, String token, boolean readOnly) {
            var address = new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), port);
            return new Endpoint(StandardProtocolFamily.INET, address, "127.0.0.1:" + port, token, readOnly);
        }

        @Override
        public String toString() {
            return "Endpoint[" + where + (token == null ? "" : ", a token") + "]";
        }
    }

    /** Finds the endpoint again for each request, since tailscaled's may move when it restarts. */
    @FunctionalInterface
    interface Locator {
        Endpoint locate() throws TailscaleUnavailable;
    }

    private final Locator locator;
    private final Duration quick;
    private final Duration issue;
    /** This process's uid and user name, which tailscaled compares with its operator. */
    private final java.util.function.IntSupplier uid;
    private final java.util.function.Supplier<String> userName;

    LocalApiClient(Locator locator, Duration quick, Duration issue) {
        this(locator, quick, issue, LocalApiClient::processUid, () -> System.getProperty("user.name", ""));
    }

    LocalApiClient(Locator locator, Duration quick, Duration issue,
                   java.util.function.IntSupplier uid, java.util.function.Supplier<String> userName) {
        this.locator = locator;
        this.quick = quick;
        this.issue = issue;
        this.uid = uid;
        this.userName = userName;
    }

    /** Whether {@code uid} owns {@code socket}; false where its owner cannot be read. */
    private static boolean ownedBy(Path socket, int uid) {
        try {
            return uid >= 0 && (Integer) Files.getAttribute(socket, "unix:uid") == uid;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * This process's effective uid, or -1 where it cannot be read: never taken for root. Read from
     * {@code /proc/self/status}, since the kernel shows root as the owner of {@code /proc/self} for
     * a process that is not dumpable.
     */
    private static int processUid() {
        var uid = dev.incusspawn.lifecycle.InstanceLifecycle.effectiveUid(Path.of("/proc/self/status"));
        try {
            return uid == null ? -1 : Integer.parseInt(uid);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** A client of the first of {@code sockets} present, looked for again before each request. */
    LocalApiClient(List<Path> sockets, Duration quick, Duration issue) {
        this(() -> firstSocket(sockets), quick, issue);
    }

    static LocalApiClient linux() {
        return new LocalApiClient(LINUX_SOCKETS, QUICK, ISSUE);
    }

    /** The first of {@code sockets} present, or not installed when none is. */
    static Endpoint firstSocket(List<Path> sockets) throws TailscaleUnavailable {
        return Endpoint.unix(sockets.stream().filter(Files::exists).findFirst()
                .orElseThrow(() -> new TailscaleUnavailable(Reason.NOT_INSTALLED, null)));
    }

    @Override
    public TailscaleStatus status() throws TailscaleUnavailable {
        var response = get("/localapi/v0/status?peers=false", quick);
        if (response.code != 200) throw failed("status", response);
        return parseStatus(json(response, "tailscaled's status"));
    }

    @Override
    public Optional<TailscaleCaller> whois(InetAddress address) throws TailscaleUnavailable {
        var addr = URLEncoder.encode(address.getHostAddress(), StandardCharsets.UTF_8);
        var response = get("/localapi/v0/whois?addr=" + addr, quick);
        if (response.code == 404) return Optional.empty();
        if (response.code != 200) throw failed("whois", response);
        return Optional.of(parseWhois(json(response, "tailscaled's whois")));
    }

    @Override
    public CertState certState(String domain) throws TailscaleUnavailable {
        var response = get("/localapi/v0/cert-status/" + checkedDomain(domain), quick);
        // Tailscale's own client reads a 404 here as a tailscaled that predates the endpoint.
        if (response.code == 404) return CertState.UNKNOWN;
        if (response.code != 200) throw failed("cert-status", response);
        var info = json(response, "tailscaled's cert-status");
        if (info.pathBoolean("Valid", false)) return CertState.CACHED;
        if (info.pathBoolean("Expired", false)) return CertState.EXPIRED;
        if (info.pathBoolean("Missing", false)) return CertState.MISSING;
        // An error that is neither: isx cannot tell whether a name was ever published.
        return CertState.UNKNOWN;
    }

    /**
     * Learned from the endpoint and tailscaled's prefs, never by asking for the certificate. At a
     * socket tailscaled gives it to root and to its operator; a uid its {@code TS_PERMIT_CERT_UID}
     * names gets it too, which isx cannot read, so such a user is told it is not the operator. A
     * tailscaled run as this user, such as one in userspace networking, owns its socket, and how it
     * treats its own user is not the operator check, so isx cannot tell.
     */
    @Override
    public CertAccess certAccess() throws TailscaleUnavailable {
        var endpoint = locator.locate();
        if (endpoint.token() != null) return endpoint.readOnly() ? CertAccess.ADMINISTRATORS_ONLY : CertAccess.ALLOWED;
        if (uid.getAsInt() == 0) return CertAccess.ALLOWED;
        if (endpoint.address() instanceof UnixDomainSocketAddress socket && ownedBy(socket.getPath(), uid.getAsInt())) {
            return CertAccess.UNKNOWN;
        }
        var response = get(endpoint, "/localapi/v0/prefs", quick);
        // A tailscaled that will not say who its operator is leaves isx unable to tell
        if (response.code != 200) return CertAccess.UNKNOWN;
        var operator = json(response, "tailscaled's prefs").pathText("OperatorUser", "");
        var user = userName.get();
        return !operator.isEmpty() && (operator.equals(user) || operator.equals(Integer.toString(uid.getAsInt())))
                ? CertAccess.ALLOWED : CertAccess.NOT_OPERATOR;
    }

    @Override
    public TailscaleCertificate certificate(String domain) throws TailscaleUnavailable {
        var path = "/localapi/v0/cert/" + checkedDomain(domain) + "?type=pair";
        var endpoint = locator.locate();
        var response = get(endpoint, path, issue);
        if (response.code == 403) {
            // At a socket tailscaled names an operator; the app knows no such step, so its own words say why.
            throw new TailscaleUnavailable(Reason.NO_CERT_PERMISSION,
                    endpoint.token() == null ? OPERATOR_CERT_PERMISSION : "cert answered 403 " + firstLine(response.body)
                            + " (Tailscale's app gives it only to this Mac's administrators)");
        }
        if (response.code != 200) throw failed("cert", response);
        try {
            return TailscaleCertificate.fromPemPair(response.body);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new TailscaleUnavailable(Reason.FAILED, "isx could not read the certificate: " + e.getMessage(), e);
        }
    }

    static TailscaleStatus parseStatus(JqValue status) {
        var running = "Running".equals(status.pathText("BackendState", ""));
        var self = status.path("Self");
        var addresses = addresses(Jjq.isMissing(self) ? status.path("TailscaleIPs") : self.path("TailscaleIPs"));
        var dnsName = withoutTrailingDot(self.pathText("DNSName", ""));
        long owner = self.pathLong("UserID", 0);
        var login = owner == 0 ? "" : status.path("User").path(Long.toString(owner)).pathText("LoginName", "");
        var tagged = !strings(self.path("Tags")).isEmpty();
        var certDomains = strings(status.path("CertDomains")).stream().map(LocalApiClient::withoutTrailingDot).toList();
        return new TailscaleStatus(running, addresses, dnsName, self.pathText("ID", ""),
                self.pathLong("NodeID", 0), owner, login, tagged, certDomains);
    }

    static TailscaleCaller parseWhois(JqValue whois) {
        var node = whois.path("Node");
        return new TailscaleCaller(node.pathText("StableID", ""), node.pathLong("ID", 0),
                node.pathLong("User", 0), node.pathLong("Sharer", 0),
                whois.path("UserProfile").pathText("LoginName", ""), strings(node.path("Tags")));
    }

    private static List<InetAddress> addresses(JqValue list) {
        var out = new ArrayList<InetAddress>();
        for (var ip : strings(list)) {
            // Only literal addresses: InetAddress.ofLiteral never resolves a name.
            try {
                out.add(InetAddress.ofLiteral(ip));
            } catch (IllegalArgumentException notAnAddress) {
                // skip it
            }
        }
        return out;
    }

    private static List<String> strings(JqValue list) {
        if (list == null || !list.isArray()) return List.of();
        return list.asList().stream().filter(JqValue::isString).map(JqValue::stringValue).toList();
    }

    private static String withoutTrailingDot(String name) {
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }

    /** A MagicDNS name, never anything that could reach another path or a query. */
    static String checkedDomain(String domain) throws TailscaleUnavailable {
        var ok = domain != null && !domain.isEmpty() && domain.length() <= 253
                && domain.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '.' || c == '-')
                && !domain.startsWith(".") && !domain.startsWith("-") && !domain.contains("..");
        if (!ok) throw new TailscaleUnavailable(Reason.FAILED, "not a Tailscale name: " + domain);
        return domain.toLowerCase(Locale.ROOT);
    }

    private static JqValue json(Response response, String what) throws TailscaleUnavailable {
        try {
            return Jjq.parseForeign(response.body, what);
        } catch (IllegalArgumentException e) {
            throw new TailscaleUnavailable(Reason.FAILED, e.getMessage(), e);
        }
    }

    private static TailscaleUnavailable failed(String what, Response response) {
        return new TailscaleUnavailable(Reason.FAILED,
                what + " answered " + response.code + " " + firstLine(response.body));
    }

    static String firstLine(byte[] body) {
        var text = new String(body, 0, Math.min(body.length, 200), StandardCharsets.UTF_8).strip();
        int nl = text.indexOf('\n');
        var line = nl < 0 ? text : text.substring(0, nl);
        return dev.incusspawn.util.OutputFormat.oneLine(line);
    }

    record Response(int code, byte[] body) {}

    private Response get(String path, Duration timeout) throws TailscaleUnavailable {
        return get(locator.locate(), path, timeout);
    }

    private Response get(Endpoint endpoint, String path, Duration timeout) throws TailscaleUnavailable {
        var timedOut = new AtomicBoolean();
        SocketChannel channel;
        try {
            channel = SocketChannel.open(endpoint.family());
        } catch (IOException e) {
            throw new TailscaleUnavailable(Reason.UNREACHABLE, e.getMessage(), e);
        }
        var deadline = TransportTimer.shared().schedule(() -> {
            timedOut.set(true);
            try {
                channel.close();
            } catch (IOException ignored) {
                // closing is all the deadline does
            }
        }, timeout.toMillis(), TimeUnit.MILLISECONDS);
        try (channel) {
            try {
                channel.connect(endpoint.address());
            } catch (IOException e) {
                if (timedOut.get()) throw new TailscaleUnavailable(Reason.UNREACHABLE, "no answer within " + timeout.toSeconds() + " s", e);
                throw new TailscaleUnavailable(Reason.UNREACHABLE, endpoint.where() + ": " + e.getMessage(), e);
            }
            // Tailscale's own client sends the token as the password with no user name.
            var auth = endpoint.token() == null ? "" : "Authorization: Basic "
                    + Base64.getEncoder().encodeToString((":" + endpoint.token()).getBytes(StandardCharsets.UTF_8)) + "\r\n";
            var request = "GET " + path + " HTTP/1.0\r\nHost: " + HOST + "\r\n" + auth + "Connection: close\r\n\r\n";
            var out = ByteBuffer.wrap(request.getBytes(StandardCharsets.US_ASCII));
            while (out.hasRemaining()) channel.write(out);
            var raw = new ByteArrayOutputStream();
            var buffer = ByteBuffer.allocate(16 * 1024);
            while (channel.read(buffer) >= 0) {
                raw.write(buffer.array(), 0, buffer.position());
                buffer.clear();
                if (raw.size() > MAX_RESPONSE) throw new TailscaleUnavailable(Reason.FAILED, "answer larger than " + MAX_RESPONSE + " bytes");
            }
            return parseResponse(raw.toByteArray());
        } catch (ClosedChannelException e) {
            throw new TailscaleUnavailable(Reason.UNREACHABLE,
                    timedOut.get() ? "no answer within " + timeout.toSeconds() + " s" : "connection closed", e);
        } catch (TailscaleUnavailable e) {
            throw e;
        } catch (IOException e) {
            throw new TailscaleUnavailable(Reason.UNREACHABLE, e.getMessage(), e);
        } finally {
            deadline.cancel(false);
        }
    }

    /** An HTTP/1.x response: its status code and body, a chunked one decoded. */
    static Response parseResponse(byte[] raw) throws TailscaleUnavailable {
        int headEnd = indexOf(raw, new byte[]{'\r', '\n', '\r', '\n'});
        if (headEnd < 0) throw new TailscaleUnavailable(Reason.FAILED, "tailscaled sent no complete HTTP head");
        var head = new String(raw, 0, headEnd, StandardCharsets.ISO_8859_1).split("\n", -1);
        var statusLine = head[0].strip().split(" ", 3);
        int code;
        try {
            if (statusLine.length < 2 || !statusLine[0].startsWith("HTTP/1.")) throw new NumberFormatException();
            code = Integer.parseInt(statusLine[1]);
        } catch (NumberFormatException e) {
            throw new TailscaleUnavailable(Reason.FAILED, "tailscaled sent no HTTP status line");
        }
        var chunked = false;
        for (int i = 1; i < head.length; i++) {
            int colon = head[i].indexOf(':');
            if (colon > 0 && head[i].substring(0, colon).strip().equalsIgnoreCase("Transfer-Encoding")
                    && head[i].substring(colon + 1).strip().toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            }
        }
        var body = java.util.Arrays.copyOfRange(raw, headEnd + 4, raw.length);
        return new Response(code, chunked ? dechunk(body) : body);
    }

    private static byte[] dechunk(byte[] body) throws TailscaleUnavailable {
        var out = new ByteArrayOutputStream();
        int at = 0;
        while (true) {
            int lineEnd = indexOf(body, new byte[]{'\r', '\n'}, at);
            if (lineEnd < 0) throw new TailscaleUnavailable(Reason.FAILED, "truncated chunked answer");
            var sizeText = new String(body, at, lineEnd - at, StandardCharsets.ISO_8859_1);
            int semicolon = sizeText.indexOf(';');
            if (semicolon >= 0) sizeText = sizeText.substring(0, semicolon);
            int size;
            try {
                size = Integer.parseInt(sizeText.strip(), 16);
            } catch (NumberFormatException e) {
                throw new TailscaleUnavailable(Reason.FAILED, "bad chunk size in tailscaled's answer");
            }
            at = lineEnd + 2;
            if (size == 0) return out.toByteArray();
            if (size < 0 || at + size > body.length) throw new TailscaleUnavailable(Reason.FAILED, "truncated chunked answer");
            out.write(body, at, size);
            at += size + 2;
        }
    }

    private static int indexOf(byte[] data, byte[] needle) {
        return indexOf(data, needle, 0);
    }

    private static int indexOf(byte[] data, byte[] needle, int from) {
        outer:
        for (int i = from; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
