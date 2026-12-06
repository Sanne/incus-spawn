package dev.incusspawn.proxy;

import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * {@code https://mcp.isx.internal/mcp}: {@code isx mcp} for a coordinating agent that runs in an
 * isx instance (#915), served over MCP's Streamable HTTP transport.
 *
 * <p><b>Who may call.</b> An instance stamped {@code mcp-caller} ({@code isx branch --mcp-client}),
 * identified by its source address <em>and</em> the per-start secret it presents
 * ({@link InstanceSecret#HEADER}), and stamped: {@link InstanceRegistry#identifyWithLineage}; on macOS, where the
 * address names no instance, by the secret alone (#1583). Anything else is
 * refused before its body is read. The session is bound to the instance that opened it: a
 * session id presented from another instance is unknown there.
 *
 * <p><b>What serves it.</b> The MCP server lives in the CLI, which the proxy cannot run in
 * process, so each session is a host process, {@code isx mcp --caller-instance <name>}, whose
 * stdio this bridges: every POSTed message is one line on its stdin, and every line it writes
 * goes back as the answer to the POST that asked (matched by JSON-RPC id), or else -- a
 * notification -- on the session's GET stream. One process per instance: a new
 * {@code initialize} from it ends the previous one first, because two processes serving one
 * instance session would each count only their own instances against {@code max-instances} in {@code mcp.yaml}.
 *
 * <p><b>Contract.</b> POST a JSON-RPC message (no batches) with {@code Mcp-Session-Id} after
 * {@code initialize}: a request is answered as {@code text/event-stream} carrying its one
 * response, with comment lines meanwhile so that a tool running for an hour does not trip the
 * proxy's idle timeout; a notification or response is answered 202. GET opens the stream for
 * server notifications (one at a time; a new one replaces the old). DELETE ends the session.
 * An unknown or ended session is 404, which tells the client to {@code initialize} again.
 */
final class McpBridge {

    static final String PATH = "/mcp";
    static final String SESSION_HEADER = "Mcp-Session-Id";
    /** Larger than any message a tool accepts; a body past it is refused unread. */
    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    /** Under the MITM server's idle timeout, which would otherwise drop a long tool call. */
    static final long KEEPALIVE_MILLIS = 30_000;
    /** Notifications kept for a GET stream not yet opened; the oldest go first. */
    static final int MAX_BUFFERED = 1_000;

    private final Vertx vertx;
    private final Supplier<InstanceRegistry> registry;
    private final Function<String, List<String>> command;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    /** Held while a session starts: initializes are rare, so one lock for all instances. */
    private final Object startLock = new Object();
    private volatile boolean stopped;
    private long keepaliveTimer = -1;

    /**
     * @param command the process serving one instance's session, given its name
     */
    McpBridge(Vertx vertx, Supplier<InstanceRegistry> registry, Function<String, List<String>> command) {
        this.vertx = vertx;
        this.registry = registry;
        this.command = command;
    }

    /** The command {@code isx-proxy} runs: the {@code isx} installed beside it. */
    static List<String> isxMcp(String instance) {
        var self = ProcessHandle.current().info().command().map(Path::of).orElse(null);
        var isx = java.util.Objects.requireNonNullElse(ProxyService.isxNextTo(self), "isx");
        return List.of(isx, "mcp", "--caller-instance", instance);
    }

    void start() {
        stopped = false;
        keepaliveTimer = vertx.setPeriodic(KEEPALIVE_MILLIS, id -> {
            var current = registry.get();
            sessions.values().forEach(s -> {
                // Ended with the stamp, or the instance: nothing it holds is served any more.
                if (current != null && !current.isMcpCaller(s.instance)) {
                    ProxyLog.info("MCP session of " + s.instance + " ended: it may no longer call isx mcp");
                    end(s);
                } else {
                    s.keepalive();
                }
            });
        });
    }

    void stop() {
        stopped = true;
        if (keepaliveTimer >= 0) vertx.cancelTimer(keepaliveTimer);
        synchronized (startLock) {
            sessions.values().forEach(s -> s.process.destroy());
            sessions.clear();
        }
    }

    /**
     * Whether this request is {@code isx mcp}'s to answer: its {@code Host} or TLS SNI, read by
     * {@link CallerCheck#hostName}, is {@link ProxyConfig#MCP_DOMAIN}. Claiming both sides ensures
     * a connection opened for {@code mcp.isx.internal} cannot target a credential domain or vice versa.
     */
    static boolean claims(HttpServerRequest req) {
        return claims(CallerCheck.hostOf(req), CallerCheck.sniOf(req));
    }

    static boolean claims(String host, String sni) {
        return ProxyConfig.MCP_DOMAIN.equals(host) || ProxyConfig.MCP_DOMAIN.equals(sni);
    }

    /** As above, for a WebSocket handshake, which {@code isx mcp} refuses. */
    static boolean claims(io.vertx.core.http.ServerWebSocketHandshake ws) {
        return ProxyConfig.MCP_DOMAIN.equals(CallerCheck.hostOf(ws)) || ProxyConfig.MCP_DOMAIN.equals(CallerCheck.sniOf(ws));
    }

    /**
     * Serve one request to {@link ProxyConfig#MCP_DOMAIN}; with {@code bySecretAlone}, a caller
     * whose address is no instance may be identified by its secret ({@link InstanceRegistry#identify(String, String, boolean)}).
     * {@code identified} is told who the caller is, null for nobody, once that is decided, stamped or not.
     */
    void handle(HttpServerRequest req, String address, boolean bySecretAlone,
                Consumer<InstanceRegistry.Caller> identified) {
        req.pause();
        var repeated = CallerCheck.repeatedHeader(req);
        if (repeated != null) {
            refuse(req, 400, repeated);
            return;
        }
        var host = CallerCheck.hostOf(req);
        var sni = CallerCheck.sniOf(req);
        if (host == null || !host.equals(sni)) {
            refuse(req, 421, "this connection is for " + sni + ", not " + host);
            return;
        }
        if (!PATH.equals(req.path())) {
            refuse(req, 404, "isx mcp is served at https://" + ProxyConfig.MCP_DOMAIN + PATH);
            return;
        }
        var secret = req.getHeader(InstanceSecret.HEADER);
        var current = registry.get();
        if (current == null) {
            refuse(req, 503, "the proxy cannot tell instances apart yet; try again shortly");
            return;
        }
        CallerCheck.identify(vertx, req, current, r -> r.identifyWithLineage(address, secret, bySecretAlone), caller -> {
            identified.accept(caller == null ? null : caller.caller());
            if (caller != null && caller.mcpCaller()) serve(req, caller.instanceName());
            else refuse(req, 403, whyNot(current, address, bySecretAlone, caller));
        });
    }

    private static String whyNot(InstanceRegistry registry, String address, boolean bySecretAlone,
                                 InstanceRegistry.Identified instance) {
        if (instance == null) return CallerCheck.unidentified(registry, address, bySecretAlone, "isx mcp");
        return "instance '" + instance.instanceName() + "' may not call isx mcp: the proxy serves it only to an instance"
                + " branched with 'isx branch --mcp-client', or from a template that makes coordinators";
    }

    private void serve(HttpServerRequest req, String instance) {
        var method = req.method();
        if (method == HttpMethod.POST) {
            readBody(req, body -> post(req, instance, body));
            return;
        }
        var session = sessionOf(req, instance);
        if (session == null) {
            refuse(req, 404, "no such MCP session; initialize again");
        } else if (method == HttpMethod.GET) {
            session.openStream(req.response());
            req.resume();
        } else if (method == HttpMethod.DELETE) {
            end(session);
            req.resume();
            req.response().setStatusCode(200).end();
        } else {
            refuse(req, 405, "POST, GET or DELETE");
        }
    }

    private Session sessionOf(HttpServerRequest req, String instance) {
        var id = req.getHeader(SESSION_HEADER);
        var session = sessions.get(instance);
        return session != null && session.id.equals(id) ? session : null;
    }

    private void readBody(HttpServerRequest req, java.util.function.Consumer<Buffer> then) {
        var length = req.getHeader("Content-Length");
        try {
            if (length != null && Long.parseLong(length.strip()) > MAX_BODY_BYTES) {
                refuse(req, 413, "a message is limited to " + MAX_BODY_BYTES + " bytes");
                return;
            }
        } catch (NumberFormatException e) {
            refuse(req, 400, "bad Content-Length");
            return;
        }
        var body = Buffer.buffer();
        var refused = new boolean[1];
        req.handler(chunk -> {
            if (refused[0]) return;
            if (body.length() + chunk.length() > MAX_BODY_BYTES) {
                refused[0] = true;
                refuse(req, 413, "a message is limited to " + MAX_BODY_BYTES + " bytes");
                return;
            }
            body.appendBuffer(chunk);
        });
        req.endHandler(v -> {
            if (!refused[0]) then.accept(body);
        });
        req.resume();
    }

    private void post(HttpServerRequest req, String instance, Buffer body) {
        JqValue message;
        try {
            message = Jjq.parseForeign(body.getBytes(), "the MCP request");
        } catch (RuntimeException e) {
            refuse(req, 400, Jjq.brief(e));
            return;
        }
        if (!message.isObject()) {
            refuse(req, 400, "one JSON-RPC message per POST; batches are not accepted");
            return;
        }
        // One line on the child's stdin: re-serialized, so it holds no newline whatever was sent.
        var line = message.toJsonString();
        var isRequest = !message.path("method").isNull() && message instanceof JqObject reqObj
                && reqObj.keys().contains("id");
        if (isRequest && "initialize".equals(message.pathText("method", ""))) {
            vertx.executeBlocking(() -> startSession(instance), false).onComplete(ar -> {
                if (ar.failed()) {
                    ProxyLog.warn("Could not start isx mcp for " + instance + ": " + ar.cause().getMessage());
                    refuse(req, 502, "could not start isx mcp on the host: " + ar.cause().getMessage());
                    return;
                }
                var session = ar.result();
                req.response().putHeader(SESSION_HEADER, session.id);
                session.request(message.getField("id"), line, req.response());
            });
            return;
        }
        var session = sessionOf(req, instance);
        if (session == null) {
            refuse(req, 404, "no such MCP session; initialize again");
        } else if (isRequest) {
            session.request(message.getField("id"), line, req.response());
        } else {
            session.write(line);
            req.response().setStatusCode(202).end();
        }
    }

    /** End the instance's previous session, if any, and start its process. Blocks. */
    Session startSession(String instance) throws IOException {
        synchronized (startLock) {
            if (stopped) throw new IOException("MCP bridge stopped");
            var previous = sessions.remove(instance);
            if (previous != null) {
                // Gone before the next one starts: both would hold the same instances.
                previous.process.destroy();
                try {
                    if (!previous.process.waitFor(10, TimeUnit.SECONDS)) {
                        previous.process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while ending the previous session");
                }
                if (stopped) throw new IOException("MCP bridge stopped");
            }
            var process = new ProcessBuilder(command.apply(instance))
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            // Random and unguessable, though it is only valid from the instance that opened it.
            var session = new Session(instance, InstanceSecret.generate(), process);
            sessions.put(instance, session);
            session.startPumps();
            ProxyLog.info("MCP session for " + instance + " started (isx mcp pid " + process.pid() + ")");
            return session;
        }
    }

    private void end(Session session) {
        sessions.remove(session.instance, session);
        session.process.destroy();
    }

    private static void refuse(HttpServerRequest req, int status, String message) {
        CallerCheck.refuse(req, status, message);
    }

    /** Start {@code resp} as an event stream. */
    private static void beginEventStream(HttpServerResponse resp) {
        if (resp.headWritten()) return;
        resp.setChunked(true).setStatusCode(200)
                .putHeader("Content-Type", "text/event-stream")
                .putHeader("Cache-Control", "no-cache");
    }

    /**
     * Write {@code text} (if any) to {@code resp}, ending it if {@code end}; nothing once the
     * client has gone.
     */
    private static void send(HttpServerResponse resp, String text, boolean end) {
        try {
            if (resp.ended() || resp.closed()) return;
            if (end) {
                if (text == null) resp.end();
                else resp.end(text);
            } else {
                resp.write(text);
            }
        } catch (IllegalStateException ignored) {
            // the client went away meanwhile
        }
    }

    private static String event(String message) {
        return "event: message\ndata: " + message + "\n\n";
    }

    /** A request waiting for its response. */
    private record Pending(JqValue id, HttpServerResponse resp) {}

    /** One instance's session: its {@code isx mcp} process and the exchanges waiting on it. */
    final class Session {
        final String instance;
        final String id;
        final Process process;
        private final LinkedBlockingQueue<String> toChild = new LinkedBlockingQueue<>();
        /** By the JSON text of the request's id. */
        private final Map<String, Pending> pending = new HashMap<>();
        private final ArrayDeque<String> buffered = new ArrayDeque<>();
        private HttpServerResponse stream;
        private boolean ended;
        private Thread stdinPump;

        Session(String instance, String id, Process process) {
            this.instance = instance;
            this.id = id;
            this.process = process;
        }

        void startPumps() {
            stdinPump = Thread.ofVirtual().name("isx-mcp-in-" + instance).start(() -> {
                try (OutputStream in = process.getOutputStream()) {
                    while (true) {
                        var line = toChild.take();
                        in.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                        in.flush();
                    }
                } catch (IOException | InterruptedException e) {
                    // the process ended; onExit reports it
                }
            });
            Thread.ofVirtual().name("isx-mcp-out-" + instance).start(() -> {
                try (var out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = out.readLine()) != null) {
                        if (!line.isBlank()) fromChild(line);
                    }
                } catch (IOException e) {
                    // the process ended
                }
            });
            process.onExit().thenRun(this::exited);
        }

        void write(String line) {
            toChild.add(line);
        }

        synchronized void request(JqValue id, String line, HttpServerResponse resp) {
            if (ended) {
                answer(resp, error(id, "isx mcp has ended; initialize again"));
                return;
            }
            beginEventStream(resp);
            pending.put(id.toJsonString(), new Pending(id, resp));
            write(line);
        }

        synchronized void openStream(HttpServerResponse resp) {
            if (stream != null) send(stream, null, true);
            stream = resp;
            beginEventStream(resp);
            resp.closeHandler(v -> {
                synchronized (Session.this) {
                    if (stream == resp) stream = null;
                }
            });
            send(resp, ": " + instance + "\n\n", false);
            while (!buffered.isEmpty()) send(resp, event(buffered.poll()), false);
        }

        private void fromChild(String line) {
            // Parsed outside the lock, which the event loop takes too: a line may be megabytes.
            JqValue message;
            try {
                message = JqValues.parseStrict(line);
            } catch (RuntimeException e) {
                ProxyLog.warn("isx mcp for " + instance + " wrote a line that is not JSON; dropped");
                return;
            }
            var isResponse = message instanceof JqObject respObj && !respObj.keys().contains("method")
                    && respObj.keys().contains("id")
                    && (respObj.keys().contains("result") || respObj.keys().contains("error"));
            synchronized (this) {
                if (isResponse) {
                    // Its asker may have left; a response never goes to the stream.
                    var waiting = pending.remove(message.getField("id").toJsonString());
                    if (waiting != null) answer(waiting.resp(), line);
                } else if (stream != null) {
                    send(stream, event(line), false);
                } else {
                    if (buffered.size() >= MAX_BUFFERED) buffered.poll();
                    buffered.add(line);
                }
            }
        }

        synchronized void keepalive() {
            pending.values().forEach(p -> send(p.resp(), ": keepalive\n\n", false));
            if (stream != null) send(stream, ": keepalive\n\n", false);
        }

        private synchronized void exited() {
            ended = true;
            // Blocked on the queue otherwise, holding this session for the proxy's lifetime.
            stdinPump.interrupt();
            sessions.remove(instance, this);
            ProxyLog.info("MCP session for " + instance + " ended (isx mcp exit " + process.exitValue() + ")");
            pending.values().forEach(p -> answer(p.resp(), error(p.id(), "isx mcp ended before answering; initialize again")));
            pending.clear();
            if (stream != null) send(stream, null, true);
            stream = null;
        }

        private static String error(JqValue id, String message) {
            var error = JqObject.builder(2).put("code", (long) -32603).put("message", message).build();
            return JqObject.builder(3).put("jsonrpc", "2.0").put("id", id).put("error", error).build().toJsonString();
        }

        private static void answer(HttpServerResponse resp, String line) {
            try {
                if (!resp.ended() && !resp.closed()) beginEventStream(resp);
            } catch (IllegalStateException ignored) {
                return;
            }
            send(resp, event(line), true);
        }
    }
}
