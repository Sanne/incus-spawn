package dev.incusspawn.incus;

import dev.incusspawn.util.UiThread;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * A transport that fails every request the TUI's UI thread makes (#3359). {@link IncusApi} puts
 * it in front of its transport only when {@link UiThread#CHECKED}, which only a test JVM sets, so
 * every Incus call a test's key or frame makes is checked, {@code FakeIncusDaemon}'s included.
 */
final class UiThreadCheckedTransport implements IncusTransport {

    private static final String SEAM = "an Incus request";

    private final IncusTransport delegate;

    private UiThreadCheckedTransport(IncusTransport delegate) {
        this.delegate = delegate;
    }

    /** {@code transport} itself unless the check is on. */
    static IncusTransport around(IncusTransport transport) {
        return UiThread.CHECKED && !(transport instanceof UiThreadCheckedTransport)
                ? new UiThreadCheckedTransport(transport) : transport;
    }

    @Override
    public RawResponse request(String method, String path, String contentType,
                               Map<String, String> extraHeaders, byte[] body) throws IOException {
        UiThread.check(SEAM, method + " " + path);
        return delegate.request(method, path, contentType, extraHeaders, body);
    }

    @Override
    public RawResponse request(String method, String path, String contentType,
                               Map<String, String> extraHeaders, byte[] body, int timeoutSeconds) throws IOException {
        UiThread.check(SEAM, method + " " + path);
        return delegate.request(method, path, contentType, extraHeaders, body, timeoutSeconds);
    }

    @Override
    public RawResponse requestPooled(String method, String path, String contentType,
                                     Map<String, String> extraHeaders, byte[] body, int timeoutSeconds) throws IOException {
        UiThread.check(SEAM, method + " " + path);
        return delegate.requestPooled(method, path, contentType, extraHeaders, body, timeoutSeconds);
    }

    @Override
    public RawResponse requestPooled(String method, String path, String contentType,
                                     Map<String, String> extraHeaders, byte[] body) throws IOException {
        UiThread.check(SEAM, method + " " + path);
        return delegate.requestPooled(method, path, contentType, extraHeaders, body);
    }

    @Override
    public RawResponse requestReplayable(String method, String path, String contentType,
                                         Map<String, String> extraHeaders, byte[] body) throws IOException {
        UiThread.check(SEAM, method + " " + path);
        return delegate.requestReplayable(method, path, contentType, extraHeaders, body);
    }

    @Override
    public RawResponse request(String method, String path, String contentType,
                               Map<String, String> extraHeaders, Path bodyFile) throws IOException {
        UiThread.check(SEAM, method + " " + path);
        return delegate.request(method, path, contentType, extraHeaders, bodyFile);
    }

    @Override
    public WsConnection openWebSocket(String wsPath) throws IOException {
        UiThread.check(SEAM, "websocket " + wsPath);
        return delegate.openWebSocket(wsPath);
    }
}
