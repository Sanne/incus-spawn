package dev.incusspawn.proxy;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.util.ByteLines;
import dev.incusspawn.util.Subprocess;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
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
 * proxy's idle timeout; a notification or response is answered 202. A message is answered 429, and not queued, for
 * one of three reasons: its process has not read the ones before it ({@link #UNREAD}, with
 * {@code Retry-After}), it is an {@code initialize} while one of its instance's starts and another waits
 * ({@link #STARTING}, with it too), or {@link #MAX_PENDING} requests wait for answers already ({@link #WAITING},
 * without one, since a slot frees only when an answer comes, its client leaves or it is cancelled). A request reusing
 * the id of one still waiting is answered 409 ({@link #ID_IN_USE}), and a request whose client leaves is cancelled in
 * {@code isx mcp} as the client would have cancelled it. Each request reaches {@code isx mcp} under an id of the
 * bridge's own, and its answer goes back under the client's, so an answer to an abandoned or cancelled request never
 * reaches a later one that reuses its id (#3107). A response to a request of {@code isx mcp} that finds no
 * room is answered 429 ({@link #RESPONSE_REFUSED}), and {@code isx mcp} is sent an error for its request in its place,
 * since no client sends a response again. GET opens the stream for
 * server notifications and {@code isx mcp}'s own requests to the client (one at a time; a new one replaces the old). DELETE ends the session.
 * An unknown or ended session is 404, which tells the client to {@code initialize} again.
 *
 * <p><b>Two routes, never one caller on both</b> (#3337). The same contract serves
 * {@code https://mcp.isx.internal/workshop}, the workshop server ({@code isx mcp --workshop}), to an
 * instance stamped {@code workshop-session}, one bridge per {@link Route}, each with its own
 * sessions and bounds. An instance reaches a route only with that route's stamp and without the
 * other's: a coordinator never reaches the workshop server, a workshop instance never the
 * coordinator's tools, and one stamped both reaches neither.
 */
final class McpBridge {

    static final String PATH = "/mcp";
    /** Where the workshop server is served (#3337). */
    static final String WORKSHOP_PATH = "/workshop";

    /** Which server a bridge serves, and to whom. */
    enum Route {
        /** {@code isx mcp} for a coordinator, stamped {@code mcp-caller} (#915). */
        COORDINATOR(PATH, "isx mcp"),
        /** {@code isx mcp --workshop} for an {@code isx workshop} instance, stamped {@code workshop-session} (#3337). */
        WORKSHOP(WORKSHOP_PATH, "the isx workshop server");

        final String path;
        /** What it serves, as a refusal names it. */
        final String server;

        Route(String path, String server) {
            this.path = path;
            this.server = server;
        }

        /** Whether {@code caller} may use this route: its own stamp, and not the other route's. */
        boolean admits(InstanceRegistry.Identified caller) {
            return this == COORDINATOR ? caller.mcpCaller() && !caller.workshop() : caller.workshop() && !caller.mcpCaller();
        }

        /**
         * Whether {@code registry} still admits {@code instance}, by the same rule as {@link #admits},
         * to the session {@code admittedBy} opened: a workshop session only while the instance holds
         * that same workshop session, since another is another person's workshop (#3337).
         */
        boolean stillAdmits(InstanceRegistry registry, String instance, String admittedBy) {
            var mcpCaller = registry.isMcpCaller(instance);
            var workshop = registry.workshopSession(instance);
            return this == COORDINATOR ? mcpCaller && workshop == null
                    : workshop != null && workshop.equals(admittedBy) && !mcpCaller;
        }

        /**
         * What binds a session of this route to the instance's stamp: its workshop session on
         * {@link #WORKSHOP}, nothing on {@link #COORDINATOR}.
         */
        String admission(InstanceRegistry.Identified caller) {
            return this == WORKSHOP ? caller.workshopSession() : null;
        }

        /** Why {@code instance}, identified, may not use this route. */
        String refusal(InstanceRegistry.Identified instance) {
            var name = "instance '" + instance.instanceName() + "'";
            if (instance.mcpCaller() && instance.workshop()) {
                return name + " may not call " + server + ": it holds both the coordinator's grant and a workshop session,"
                        + " and the proxy serves neither to an instance that holds both";
            }
            if (this == COORDINATOR) {
                return instance.workshop()
                        ? name + " may not call isx mcp: it is a workshop instance, served only at https://"
                                + ProxyConfig.MCP_DOMAIN + WORKSHOP_PATH
                        : name + " may not call isx mcp: the proxy serves it only to an instance"
                                + " branched with 'isx branch --mcp-client', or from a template that makes coordinators";
            }
            return name + " may not call " + server + ": the proxy serves it only to an instance that isx workshop made";
        }
    }
    static final String SESSION_HEADER = "Mcp-Session-Id";
    /** Larger than any message a tool accepts; a body past it is refused unread. */
    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    /** Under the MITM server's idle timeout, which would otherwise drop a long tool call. */
    static final long KEEPALIVE_MILLIS = 30_000;
    /** Notifications kept for a GET stream not yet opened; the oldest go first. */
    static final int MAX_BUFFERED = 1_000;
    /**
     * Bytes of a session's messages waiting for its {@code isx mcp} to read them. The process reads
     * one line at a time, so a guest posting faster than it reads would otherwise grow the shared
     * proxy's heap without end; past this a message is answered 429 and never queued.
     */
    static final long MAX_QUEUED_BYTES = 4L * MAX_BODY_BYTES;
    /**
     * Bytes past {@link #MAX_QUEUED_BYTES} a cancellation, {@code notifications/initialized} or a
     * response to a request of isx mcp may still take: a client never sends a refused cancel or
     * response again, and each frees what waits rather than adding to it.
     */
    static final long RESERVED_QUEUED_BYTES = 64 * 1024;
    /** Messages waiting for the process to read them, however small. */
    static final int MAX_QUEUED = 1_000;
    /** Requests of one session waiting for their answers, each holding its POST open. */
    static final int MAX_PENDING = 256;
    /** Messages past {@link #MAX_QUEUED} those same messages may still take, so a client can cancel every request it waits on. */
    static final int RESERVED_QUEUED = MAX_PENDING;
    /** What a refused message's {@code Retry-After} says, in seconds. */
    static final String RETRY_AFTER_SECONDS = "1";

    private final Vertx vertx;
    private final Route route;
    private final Supplier<InstanceRegistry> registry;
    private final Function<String, List<String>> command;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    /**
     * Sessions {@link #end} stopped whose process may still be releasing what it held, by instance:
     * the instance's next session waits for it ({@link #startSession}).
     */
    private final Map<String, Session> ending = new ConcurrentHashMap<>();
    /**
     * Held while inserting into {@link #sessions} or shutting down. Stopping an instance's previous
     * session runs outside this lock, so one slow exit never stalls other instances or {@link #stop()}.
     */
    private final Object startLock = new Object();
    /**
     * Each instance with an {@code initialize} being started, and the one waiting for it to end, if
     * any. The one that waits holds no worker, so however many an instance sends, it holds at most
     * one of the pool that every instance's TLS handshakes and cache disk work share (#3628). Its own lock.
     */
    private final Map<String, java.util.Optional<Initialize>> initializing = new HashMap<>();

    /** An {@code initialize} to answer, on the context it arrived on. */
    private record Initialize(HttpServerRequest req, String instance, String admission, JqObject message, Context context) {}

    /**
     * Bytes of POST bodies still being read, per instance, at most {@link #MAX_QUEUED_BYTES}. An
     * instance's entry is added to and taken from only inside {@code compute}, and removed there at zero.
     */
    private final Map<String, Long> inFlightBodyBytes = new ConcurrentHashMap<>();
    private volatile boolean stopped;

    /** Counts {@code bytes} more as being read for {@code instance}, unless that would pass the bound. */
    private boolean reserveBodyBytes(String instance, long bytes) {
        var reserved = new boolean[1];
        inFlightBodyBytes.compute(instance, (k, current) -> {
            long held = current == null ? 0 : current;
            if (held + bytes > MAX_QUEUED_BYTES) return current;
            reserved[0] = true;
            return held + bytes;
        });
        return reserved[0];
    }

    private void releaseBodyBytes(String instance, long bytes) {
        inFlightBodyBytes.compute(instance, (k, current) -> {
            long left = (current == null ? 0 : current) - bytes;
            return left > 0 ? left : null;
        });
    }

    private long keepaliveTimer = -1;
    /** Sets the timers of a refused caller's wait for a listing ({@link CallerCheck}); a test replaces it (#3425). */
    volatile ProxyClock clock = ProxyClock.SYSTEM; // system clock: the production default, which a test replaces
    /** Tests only: handed each session once its process has started. */
    volatile java.util.function.Consumer<Session> sessionStarted = session -> {};

    /**
     * @param command the process serving one instance's session, given its name
     */
    McpBridge(Vertx vertx, Supplier<InstanceRegistry> registry, Function<String, List<String>> command) {
        this(vertx, Route.COORDINATOR, registry, command);
    }

    /**
     * @param route   which server this bridge serves, and to whom
     * @param command the process serving one instance's session, given its name
     */
    McpBridge(Vertx vertx, Route route, Supplier<InstanceRegistry> registry, Function<String, List<String>> command) {
        this.vertx = vertx;
        this.route = route;
        this.registry = registry;
        this.command = command;
    }

    /** The command {@code isx-proxy} runs: the {@code isx} installed beside it. */
    static List<String> isxMcp(String instance) {
        var self = ProcessHandle.current().info().command().map(Path::of).orElse(null);
        var isx = java.util.Objects.requireNonNullElse(ProxyService.isxNextTo(self), "isx");
        return List.of(isx, "mcp", "--caller-instance", instance);
    }

    /** The command {@code isx-proxy} runs for a workshop session (#3337): {@code isx mcp --workshop}. */
    static List<String> isxWorkshop(String instance) {
        var mcp = isxMcp(instance);
        return List.of(mcp.get(0), "mcp", "--workshop", "--caller-instance", instance);
    }

    void start() {
        stopped = false;
        keepaliveTimer = vertx.setPeriodic(KEEPALIVE_MILLIS, id -> sweep());
    }

    /**
     * The keepalive tick: ends each session its instance may no longer use, and keeps the others'
     * streams open. Runs on the event loop; tests call it there.
     */
    void sweep() {
        var current = registry.get();
        sessions.values().forEach(s -> {
            // Ended with the stamp, or the instance: nothing it holds is served any more.
            if (current != null && !route.stillAdmits(current, s.instance, s.admittedBy)) {
                ProxyLog.info("MCP session of " + s.instance + " ended: it may no longer call " + route.server);
                end(s);
            } else {
                s.keepalive();
            }
        });
    }

    void stop() {
        stopped = true;
        if (keepaliveTimer >= 0) vertx.cancelTimer(keepaliveTimer);
        synchronized (startLock) {
            sessions.values().forEach(McpBridge::stopProcess);
            sessions.clear();
            ending.clear();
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
        if (!route.path.equals(req.path())) {
            refuse(req, 404, route.server + " is served at https://" + ProxyConfig.MCP_DOMAIN + route.path);
            return;
        }
        var secret = req.getHeader(InstanceSecret.HEADER);
        var current = registry.get();
        if (current == null) {
            refuse(req, 503, "the proxy cannot tell instances apart yet; try again shortly");
            return;
        }
        CallerCheck.identify(vertx, clock, req, current, r -> r.identifyWithLineage(address, secret, bySecretAlone), caller -> {
            identified.accept(caller == null ? null : caller.caller());
            if (caller != null && route.admits(caller)) serve(req, caller.instanceName(), route.admission(caller));
            else refuse(req, 403, whyNot(current, address, bySecretAlone, caller));
        });
    }

    private String whyNot(InstanceRegistry registry, String address, boolean bySecretAlone,
                          InstanceRegistry.Identified instance) {
        if (instance == null) return CallerCheck.unidentified(registry, address, bySecretAlone, route.server);
        return route.refusal(instance);
    }

    /** Serve {@code instance}, admitted by {@code admission} ({@link Route#admission}). */
    private void serve(HttpServerRequest req, String instance, String admission) {
        var method = req.method();
        if (method == HttpMethod.POST) {
            readBody(req, instance, body -> post(req, instance, admission, body));
            return;
        }
        var session = sessionOf(req, instance, admission);
        if (session == null) {
            refuse(req, 404, "no such MCP session; initialize again");
        } else if (method == HttpMethod.GET) {
            if (session.openStream(req.response())) req.resume();
            else refuse(req, 404, "no such MCP session; initialize again");
        } else if (method == HttpMethod.DELETE) {
            end(session);
            req.resume();
            req.response().setStatusCode(200).end();
        } else {
            refuse(req, 405, "POST, GET or DELETE");
        }
    }

    /**
     * The instance's session the request names, only while what admitted the caller is what opened
     * it: a workshop session opened under a stamp since replaced is unknown (#3337).
     */
    private Session sessionOf(HttpServerRequest req, String instance, String admission) {
        var id = req.getHeader(SESSION_HEADER);
        var session = sessions.get(instance);
        return session != null && session.id.equals(id) && java.util.Objects.equals(session.admittedBy, admission)
                ? session : null;
    }

    private void readBody(HttpServerRequest req, String instance, java.util.function.Consumer<Buffer> then) {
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
        var body = new Buffer[] { Buffer.buffer() };
        var accounted = new long[1];
        var finished = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable release = () -> {
            if (finished.compareAndSet(false, true)) {
                body[0] = null;
                if (accounted[0] > 0) releaseBodyBytes(instance, accounted[0]);
                accounted[0] = 0;
            }
        };
        req.response().closeHandler(v -> release.run());
        req.exceptionHandler(e -> release.run());
        req.handler(chunk -> {
            if (finished.get()) return;
            var current = body[0];
            if (current == null) return;
            int added = chunk.length();
            if (current.length() + added > MAX_BODY_BYTES) {
                release.run();
                req.handler(null);
                var resp = req.response();
                if (!resp.ended() && !resp.closed()) resp.putHeader("Connection", "close");
                refuse(req, 413, "a message is limited to " + MAX_BODY_BYTES + " bytes");
                return;
            }
            if (!reserveBodyBytes(instance, added)) {
                release.run();
                req.handler(null);
                tooMany(req, UNREAD);
                return;
            }
            accounted[0] += added;
            current.appendBuffer(chunk);
        });
        req.endHandler(v -> {
            var completed = body[0];
            if (finished.get() || completed == null) return;
            req.response().closeHandler(null);
            release.run();
            then.accept(completed);
        });
        req.resume();
    }

    private void post(HttpServerRequest req, String instance, String admission, Buffer body) {
        JqValue parsed;
        try {
            parsed = Jjq.parseForeignLazily(body.getBytes(), "the MCP request");
        } catch (RuntimeException e) {
            refuse(req, 400, Jjq.brief(e));
            return;
        }
        if (!(parsed instanceof JqObject message)) {
            refuse(req, 400, "one JSON-RPC message per POST; batches are not accepted");
            return;
        }
        var isRequest = !message.path("method").isNull() && message.has("id");
        if (isRequest && "initialize".equals(message.pathText("method", ""))) {
            initialize(new Initialize(req, instance, admission, message, vertx.getOrCreateContext()));
            return;
        }
        var session = sessionOf(req, instance, admission);
        if (session == null) {
            refuse(req, 404, "no such MCP session; initialize again");
        } else if (isRequest) {
            var refusal = session.request(message, req.response(), false);
            if (refusal != null) refuseRequest(req, refusal);
        } else if (message.path("method").isNull() && isResponse(message)) {
            if (session.respond(message)) req.response().setStatusCode(202).end();
            else refuse(req, 429, RESPONSE_REFUSED);
        } else {
            var cancel = "notifications/cancelled".equals(message.pathText("method", ""));
            // Accepted even when isx mcp could not be told: sent again, it would find no request waiting.
            if (cancel) session.cancelled(message);
            if (cancel || session.write(Jjq.toJsonLine(message), isReserved(message))) req.response().setStatusCode(202).end();
            else tooMany(req, UNREAD);
        }
    }

    /**
     * Start {@code asked}'s session, or keep it for when the instance's start under way ends. Refused
     * when another waits already, unless that one's client has left.
     */
    private void initialize(Initialize asked) {
        boolean start;
        synchronized (initializing) {
            var waiting = initializing.get(asked.instance());
            start = waiting == null;
            if (start) {
                initializing.put(asked.instance(), java.util.Optional.empty());
            } else if (waiting.isEmpty() || waiting.get().req().response().closed()) {
                initializing.put(asked.instance(), java.util.Optional.of(asked));
                return;
            }
        }
        if (start) startAndAnswer(asked);
        else tooMany(asked.req(), STARTING);
    }

    /** The instance's start under way has ended: start the one that waited for it, if its client is still there. */
    private void startNext(String instance) {
        Initialize next;
        synchronized (initializing) {
            next = initializing.get(instance).filter(waiting -> !waiting.req().response().closed()).orElse(null);
            if (next == null) initializing.remove(instance);
            else initializing.put(instance, java.util.Optional.empty());
        }
        if (next != null) next.context().runOnContext(v -> startAndAnswer(next));
    }

    /** On the request's own context, which its answer is written on too. */
    private void startAndAnswer(Initialize asked) {
        vertx.executeBlocking(() -> startSession(asked.instance(), asked.admission()), false).onComplete(ar -> {
            try {
                if (ar.succeeded()) {
                    opened(asked, ar.result());
                } else {
                    ProxyLog.warn("Could not start isx mcp for " + asked.instance() + ": " + ar.cause().getMessage());
                    refuse(asked.req(), 502, "could not start isx mcp on the host: " + ar.cause().getMessage());
                }
            } finally {
                startNext(asked.instance()); // whatever happened, or the instance could never initialize again
            }
        });
    }

    /** Pass {@code asked} on to the {@code session} started for it. */
    private void opened(Initialize asked, Session session) {
        var resp = asked.req().response();
        if (resp.closed()) {
            // Its client left while the process started, so it never learns the session's id:
            // nothing could use or end the process, which would stay up until the next initialize.
            end(session);
            return;
        }
        resp.putHeader(SESSION_HEADER, session.id);
        var refusal = session.request(asked.message(), resp, true);
        if (refusal != null) refuseRequest(asked.req(), refusal);
    }

    /** As below, for a session nothing but the instance's name binds. */
    Session startSession(String instance) throws IOException {
        return startSession(instance, null);
    }

    /**
     * End the instance's previous session, if any, and start its process, bound to
     * {@code admission} ({@link Route#admission}). Blocks, for this instance alone: another's start
     * and {@link #stop()} do not wait for the previous session to end. Takes no lock of the
     * instance's, so never call it twice at once for one instance: {@link #initialize} sees to that.
     */
    Session startSession(String instance, String admission) throws IOException {
        if (stopped) throw new IOException("MCP bridge stopped");
        // Gone before the next one starts: both would hold the same instances.
        var previous = sessions.remove(instance);
        if (previous != null) previous.process.stop(RELEASE_GRACE);
        // Already sent SIGTERM, and killed after its grace by stopProcess: waited for, and
        // killed here only if it outlived that too. An interrupted wait leaves it to stopProcess,
        // and back in ending, so the next session still waits for it.
        var ended = ending.remove(instance);
        var gone = ended == null || ended.process.exitWithin(ENDED_WAIT).isPresent();
        if (!gone) {
            if (!Thread.currentThread().isInterrupted()) ended.process.stop(Duration.ZERO);
            else if (ended.process.handle().isAlive()) ending.putIfAbsent(instance, ended);
        }
        if (previous != null || ended != null) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("interrupted while ending the previous session");
            if (stopped) throw new IOException("MCP bridge stopped");
        }
        synchronized (startLock) {
            if (stopped) throw new IOException("MCP bridge stopped");
            var process = Subprocess.launch(command.apply(instance)).pipes().inheritStderr().start();
            // Random and unguessable, though it is only valid from the instance that opened it.
            var session = new Session(instance, InstanceSecret.generate(), admission, process);
            sessions.put(instance, session);
            session.startPumps();
            ProxyLog.info("MCP session for " + instance + " started (isx mcp pid " + process.handle().pid() + ")");
            sessionStarted.accept(session);
            return session;
        }
    }

    private void end(Session session) {
        // Only the instance's current session is recorded: one no longer in sessions has exited, or
        // startSession replaced it and waited for it, so recording it could only displace one still releasing.
        // Moved in one step, so a startSession that removes the instance's session finds it in one map or the other
        var recorded = new boolean[1];
        sessions.computeIfPresent(session.instance, (instance, current) -> {
            if (current != session) return current;
            ending.put(instance, session);
            recorded[0] = true;
            return null;
        });
        // Exited already, maybe before the put, so exited() could not take it out: nothing to wait for
        if (recorded[0] && !session.process.handle().isAlive()) ending.remove(session.instance, session);
        stopProcess(session);
    }

    /** {@link ProxyService#MCP_RELEASE_GRACE}, which a foreground proxy's exit also gives its sessions. */
    static final Duration RELEASE_GRACE = ProxyService.MCP_RELEASE_GRACE;

    /**
     * How long the next session waits for one {@link #end} stopped: its grace, then a margin for
     * the SIGKILL {@link #stopProcess} sends after it to take effect.
     */
    private static final Duration ENDED_WAIT = RELEASE_GRACE.plusSeconds(5);

    /**
     * How long the ended-session log waits for the exit code: the handle's exit can be seen before
     * the {@code Process} has recorded it.
     */
    private static final Duration EXIT_CODE_WAIT = Duration.ofSeconds(1);

    /**
     * Stops the session's process and what it started. The SIGTERM goes to the whole tree now, so a
     * proxy that exits at once still asks isx mcp to release what it holds; the wait for it is left
     * to a thread of its own, since this runs on the event loop.
     * The tree is all that isx mcp started, a process it detached included: that happens in isx mcp's
     * own process, which the proxy cannot see. Nothing a bridged isx mcp runs detaches one today, so a
     * tool that does is stopped with the session unless this changes.
     */
    private static void stopProcess(Session session) {
        session.process.stopInBackground(RELEASE_GRACE);
    }

    private static void refuse(HttpServerRequest req, int status, String message) {
        CallerCheck.refuse(req, status, message);
    }

    /**
     * A notification that may use {@link #RESERVED_QUEUED} and {@link #RESERVED_QUEUED_BYTES}: a
     * cancellation or initialized. A response to a request of isx mcp may too ({@link Session#respond}).
     */
    static boolean isReserved(JqValue message) {
        var name = message.pathText("method", "");
        return "notifications/cancelled".equals(name) || "notifications/initialized".equals(name);
    }

    /** A JSON-RPC response: an object with an id and a result or an error. */
    private static boolean isResponse(JqValue message) {
        return message instanceof JqObject obj && obj.has("id") && (obj.has("result") || obj.has("error"));
    }

    /** Why a message past {@link #MAX_QUEUED} or {@link #MAX_QUEUED_BYTES} is refused. */
    static final String UNREAD = "isx mcp has not yet read the messages sent before this one; send it again shortly";
    /**
     * Why a response to a request of isx mcp is refused: neither the backlog nor its reserve has room.
     * isx mcp is answered with an error in its place, since no client sends a response again.
     */
    static final String RESPONSE_REFUSED = "isx mcp has not yet read the messages sent before this response,"
            + " so it was not sent; isx mcp was told its request failed";
    /** Why an {@code initialize} is refused while one of its instance's starts and another waits. */
    static final String STARTING = "isx mcp is already starting for this instance and another initialize waits for it;"
            + " send it again shortly";
    /** Why a request past {@link #MAX_PENDING} is refused, though isx mcp may have read every message. */
    static final String WAITING = "too many requests are waiting for answers from isx mcp; send it again once one is answered";

    /**
     * Why a request whose id is that of one still waiting is refused: its answer could reach only
     * one of the two POSTs, and the other would wait unanswered outside {@link #MAX_PENDING}.
     */
    static final String ID_IN_USE = "a request with this id is still waiting for its answer from isx mcp;"
            + " send it with an id of its own";

    /** A request refused {@code why}: 409 for an id in use, else 429 ({@link #tooMany}). */
    private static void refuseRequest(HttpServerRequest req, String why) {
        if (ID_IN_USE.equals(why)) refuse(req, 409, why);
        else tooMany(req, why);
    }

    /**
     * A message the session has no room for, {@code why}. All but {@link #WAITING} say when to send
     * it again: the process reads within moments and a start is bounded, while a waiting request may
     * hold its slot for hours.
     */
    private static void tooMany(HttpServerRequest req, String why) {
        var resp = req.response();
        if (!WAITING.equals(why) && !resp.ended() && !resp.closed()) resp.putHeader("Retry-After", RETRY_AFTER_SECONDS);
        refuse(req, 429, why);
    }

    /** Start {@code resp} as an event stream. */
    private static void beginEventStream(HttpServerResponse resp) {
        if (resp.headWritten()) return;
        resp.setChunked(true).setStatusCode(200)
                .putHeader("Content-Type", "text/event-stream")
                .putHeader("Cache-Control", "no-cache");
    }

    /**
     * Write {@code data} (if any) to {@code resp}, ending it if {@code end}; nothing once the
     * client has gone.
     */
    private static void send(HttpServerResponse resp, Buffer data, boolean end) {
        try {
            if (resp.ended() || resp.closed()) return;
            if (end) {
                if (data == null) resp.end();
                else resp.end(data);
            } else {
                resp.write(data);
            }
        } catch (IllegalStateException ignored) {
            // the client went away meanwhile
        }
    }

    private static Buffer event(byte[] message) {
        return Buffer.buffer(message.length + 32).appendString("event: message\ndata: ").appendBytes(message).appendString("\n\n");
    }

    /** A comment line, which a client skips. */
    private static Buffer comment(String text) {
        return Buffer.buffer(": " + text + "\n\n");
    }

    /** A line of isx mcp kept for a stream not yet opened, and the id it asks the client to answer, if any. */
    private record Buffered(byte[] line, JqValue askId) {}

    /**
     * A request waiting for its response: the client's {@code id}, {@code key} its JSON text, and
     * {@code bridgeId}, the one isx mcp was sent.
     */
    private record Pending(JqValue id, String key, long bridgeId, HttpServerResponse resp) {}

    /**
     * {@code id} on its own, in one spelling, so that its JSON text is the key it is found by. As read
     * from a message it would keep the whole message in memory ({@link Jjq#parseForeignLazily}).
     * Copied, not written and parsed again: jjq writes {@code 100e10000} as {@code 1E+10002}, which
     * its parser refuses, and the request would never be answered.
     */
    private static JqValue detached(JqValue id) {
        if (id instanceof JqString string) return JqString.of(string.stringValue());
        if (id instanceof JqArray array) {
            var copy = new ArrayList<JqValue>();
            for (var value : array.arrayValue()) copy.add(detached(value));
            return JqArray.of(copy);
        }
        if (id instanceof JqObject object) {
            var copy = JqObject.builder(object.size());
            object.forEach((name, value) -> copy.put(name, detached(value)));
            return copy.build();
        }
        return id; // a number, true, false or null: none refers to the message
    }

    /** One instance's session: its {@code isx mcp} process and the exchanges waiting on it. */
    final class Session {
        final String instance;
        final String id;
        /** The workshop session that admitted its opener, null on the coordinator's route ({@link Route#admission}). */
        final String admittedBy;
        final Subprocess.Piped process;
        private final LinkedBlockingQueue<byte[]> toChild = new LinkedBlockingQueue<>();
        /** The bytes in {@link #toChild}, under the session's lock. */
        private long queuedBytes;
        /** By the JSON text of the client's id for the request. */
        private final Map<String, Pending> pending = new HashMap<>();
        /** The JSON text of the client's id of each request in {@link #pending}, by the id isx mcp was sent. */
        private final Map<Long, String> clientIds = new HashMap<>();
        /** The last id isx mcp was sent in place of a client's: each request gets a new one. */
        private long lastBridgeId;
        /**
         * The requests isx mcp sent the client and has had no response to, by the JSON text of their
         * id: each is answered once, with the client's response or with an error in its place.
         */
        private final Set<String> asked = new HashSet<>();
        private final ArrayDeque<Buffered> buffered = new ArrayDeque<>();
        private HttpServerResponse stream;
        private boolean ended;
        private Thread stdinPump;

        Session(String instance, String id, String admittedBy, Subprocess.Piped process) {
            this.instance = instance;
            this.id = id;
            this.admittedBy = admittedBy;
            this.process = process;
        }

        void startPumps() {
            stdinPump = Thread.ofVirtual().name("isx-mcp-in-" + instance).start(() -> {
                try (OutputStream in = process.input()) {
                    while (true) {
                        var line = toChild.take();
                        in.write(line);
                        in.write('\n');
                        in.flush();
                        synchronized (Session.this) {
                            queuedBytes -= line.length + 1;
                        }
                    }
                } catch (IOException | InterruptedException e) {
                    // the process ended; onExit reports it
                }
            });
            Thread.ofVirtual().name("isx-mcp-out-" + instance).start(() -> {
                // isx mcp is the host's own, so its lines have no bound: one refused would leave its asker waiting
                try (var out = new ByteLines(process.output(), Integer.MAX_VALUE)) {
                    byte[] line;
                    while ((line = out.next()) != null) {
                        if (!ByteLines.isBlank(line)) fromChild(line);
                    }
                } catch (IOException e) {
                    // the process ended
                }
            });
            process.handle().onExit().thenRun(() -> {
                // Read outside the session's lock: the code may take a moment to be recorded
                var code = process.exitWithin(EXIT_CODE_WAIT);
                exited(code.isPresent() ? String.valueOf(code.getAsInt()) : "unknown");
            });
        }

        /**
         * Queue {@code line} for the process; false, queuing nothing, when the messages it has not
         * read yet number {@link #MAX_QUEUED} or would pass {@link #MAX_QUEUED_BYTES} with it.
         * A message larger than that bound by itself still goes once nothing waits before it.
         * A {@code reserved} one may pass them by {@link #RESERVED_QUEUED} and {@link #RESERVED_QUEUED_BYTES}.
         */
        synchronized boolean write(byte[] line, boolean reserved) {
            var count = MAX_QUEUED + (reserved ? RESERVED_QUEUED : 0);
            var bound = MAX_QUEUED_BYTES + (reserved ? RESERVED_QUEUED_BYTES : 0);
            if (toChild.size() >= count || (queuedBytes > 0 && queuedBytes + line.length + 1 > bound)) {
                return false;
            }
            enqueue(line);
            return true;
        }

        /** Queue {@code line}, which the process is sent with a newline after it. */
        private void enqueue(byte[] line) {
            queuedBytes += line.length + 1;
            toChild.add(line);
        }

        /**
         * The client's response {@code message}; false when it was refused for want
         * of room. A response to a request isx mcp sent goes in the reserve ({@link #write}), and when
         * that has no room isx mcp is sent an error for the request in its place, past every bound:
         * no client sends a response again, so isx mcp would otherwise wait for it forever. That error
         * is as small as the id isx mcp wrote, and each request gets one answer, so what passes the
         * bounds is no more than isx mcp asked. A response to anything else is accepted and dropped:
         * isx mcp reads no response it did not ask for.
         */
        boolean respond(JqObject message) {
            var id = detached(message.getField("id"));
            var key = id.toJsonString();
            synchronized (this) {
                if (ended || !asked.contains(key)) return true;
            }
            // Serialized outside the lock, which isx mcp's pumps take too: a response may be megabytes
            var line = Jjq.toJsonLine(message);
            synchronized (this) {
                if (ended || !asked.remove(key)) return true;
                if (write(line, true)) return true;
                enqueue(error(id, "the client's response was refused by the isx proxy: isx mcp had not yet read"
                        + " the messages sent before it"));
            }
            ProxyLog.warn("The response of " + instance + "'s client to isx mcp's request " + shortId(key)
                    + " was refused: too many messages wait for isx mcp to read them; isx mcp was sent an error");
            return false;
        }

        /**
         * Send request {@code line}, whose answer goes to {@code resp}; null once sent or answered.
         * Otherwise why it was refused, answering and queuing nothing: {@link #WAITING} when
         * {@link #MAX_PENDING} requests wait already, {@link #UNREAD} when {@link #write} has no room,
         * {@link #ID_IN_USE} when a request with the same id still waits.
         * isx mcp is sent the request under a new id of the bridge's own, never the client's: an
         * answer isx mcp wrote for an earlier request with the client's id then finds no request
         * waiting for it, rather than the later one (#3107).
         * A request whose client leaves before its answer is cancelled in isx mcp, as its client would.
         * An {@code initialize} whose client leaves before it learns the session's id ends the session.
         */
        String request(JqObject message, HttpServerResponse resp, boolean initialize) {
            var id = detached(message.getField("id"));
            var key = id.toJsonString();
            long bridgeId;
            synchronized (this) {
                if (answeredOrGone(id, resp)) return null;
                var refusal = refusal(key);
                if (refusal != null) return refusal;
                bridgeId = ++lastBridgeId;
            }
            // Serialized outside the lock, which isx mcp's pumps take too: a request may be megabytes
            var line = Jjq.toJsonLine(message.with("id", JqNumber.of(bridgeId)));
            synchronized (this) {
                // Asked again: isx mcp may have ended meanwhile. No cancellation of this request can have
                // come: every message of a client is handled on the listener's one event loop, this one's.
                if (answeredOrGone(id, resp)) return null;
                var refusal = refusal(key);
                if (refusal != null) return refusal;
                if (!write(line, false)) return UNREAD;
                beginEventStream(resp);
                var waiting = new Pending(id, key, bridgeId, resp);
                pending.put(key, waiting);
                clientIds.put(bridgeId, key);
                // A client that left frees its slot, and isx mcp is told, as the client would have
                // told it: an exec nobody waits for must not run on. Set under the lock: once it is
                // released the answer may end the response, which then takes no handler.
                resp.closeHandler(v -> {
                    synchronized (Session.this) {
                        if (pending.get(key) == waiting) {
                            forget(waiting);
                            // MCP never cancels an initialize; ending the session below ends it.
                            if (!initialize && !ended && !write(cancellation(bridgeId), true)) {
                                ProxyLog.warn("isx mcp for " + instance + " was not told that request " + shortId(key)
                                        + " was abandoned: too many messages wait for it to read them");
                            }
                        }
                    }
                    // An initialize whose client left before the head, and with it the session's id,
                    // was written: nothing could use or end the process.
                    if (initialize && !resp.headWritten()) end(this);
                });
            }
            return null;
        }

        /** Whether a request needs nothing sent: isx mcp has ended, which {@code resp} is told, or its client left. */
        private boolean answeredOrGone(JqValue id, HttpServerResponse resp) {
            if (ended) {
                answer(resp, error(id, "isx mcp has ended; initialize again"));
                return true;
            }
            // Gone already: its close handler would never run, so nothing would free the slot.
            return resp.closed();
        }

        /** Why a request whose id is {@code key} cannot wait beside those that do, or null. */
        private String refusal(String key) {
            if (pending.containsKey(key)) return ID_IN_USE;
            return pending.size() >= MAX_PENDING ? WAITING : null;
        }

        /** {@code waiting} no longer waits: its answer, should one come, goes nowhere. */
        private void forget(Pending waiting) {
            pending.remove(waiting.key());
            clientIds.remove(waiting.bridgeId());
        }

        /**
         * The client's {@code notifications/cancelled}. isx mcp may never answer a cancelled
         * request, so its slot is freed and its POST ended now, with no response, as MCP has a
         * cancelled request end, and freed even when isx mcp could not be told: the cancel is
         * accepted either way, since sent again it would find no request waiting. isx mcp is told
         * under the id it was sent the request with. A cancellation of a request that no longer
         * waits is not passed on: the client's id could be one isx mcp was sent for another request.
         */
        void cancelled(JqObject message) {
            var params = message.path("params");
            var requestId = params.path("requestId");
            if (requestId.isNull() || !(params instanceof JqObject paramsObj)) return;
            var key = detached(requestId).toJsonString();
            Pending waiting;
            synchronized (this) {
                waiting = pending.get(key);
                if (waiting == null) return;
                forget(waiting);
                send(waiting.resp(), null, true);
            }
            var line = Jjq.toJsonLine(message.with("params",
                    paramsObj.with("requestId", JqNumber.of(waiting.bridgeId()))));
            if (!write(line, true)) {
                ProxyLog.warn("isx mcp for " + instance + " was not told that request " + shortId(waiting.key())
                        + " was cancelled: too many messages wait for it to read them");
            }
        }

        /**
         * Make {@code resp} the session's stream; false, opening nothing, when the session has ended,
         * since its process exited meanwhile and nothing would end the stream.
         */
        synchronized boolean openStream(HttpServerResponse resp) {
            if (ended) return false;
            // Gone already: it must not end the client's working stream, nor take its place.
            if (resp.closed() || resp.ended()) return true;
            if (stream != null) send(stream, null, true);
            stream = resp;
            beginEventStream(resp);
            resp.closeHandler(v -> {
                synchronized (Session.this) {
                    if (stream == resp) stream = null;
                }
            });
            send(resp, comment(instance), false);
            // A stream that closed already would drop each line unsent: what is left stays kept for the next one.
            while (!buffered.isEmpty() && !resp.closed() && !resp.ended()) send(resp, event(buffered.poll().line()), false);
            return true;
        }

        private void fromChild(byte[] line) {
            // Parsed outside the lock, which the event loop takes too: a line may be megabytes.
            JqValue message;
            try {
                message = JqValues.parseDocumentStrict(line).toLazyJqValue();
            } catch (RuntimeException e) {
                ProxyLog.warn("isx mcp for " + instance + " wrote a line that is not JSON; dropped");
                return;
            }
            var isMethod = message instanceof JqObject obj && obj.has("method");
            var response = !isMethod && isResponse(message);
            Pending answered = null;
            synchronized (this) {
                JqValue askId = null;
                if (isMethod && message instanceof JqObject ask && ask.has("id")) {
                    askId = detached(ask.getField("id"));
                    asked.add(askId.toJsonString());
                } else if ("notifications/cancelled".equals(message.pathText("method", ""))) {
                    // isx mcp gave up its own request: it reads no answer to it, and none is kept for it
                    var requestId = message.path("params").path("requestId");
                    if (!requestId.isNull()) asked.remove(detached(requestId).toJsonString());
                }
                if (response) {
                    // Its asker may have left; a response never goes to the stream. It goes back
                    // under the id its client sent.
                    var bridgeId = message.getField("id");
                    var key = bridgeId instanceof JqNumber n && n.isIntegral() ? clientIds.get(n.longValue()) : null;
                    var waiting = key == null ? null : pending.get(key);
                    if (waiting != null) {
                        forget(waiting);
                        answered = waiting;
                    }
                } else if (stream != null && !stream.closed() && !stream.ended()) {
                    send(stream, event(line), false);
                } else {
                    // A stream closed before its close handler ran would drop the line unsent: kept for the next one.
                    stream = null;
                    if (buffered.size() >= MAX_BUFFERED) dropOldest();
                    buffered.add(new Buffered(line, askId));
                }
            }
            if (answered != null) {
                // Re-serialized outside the lock: a response may be megabytes and the event loop takes this lock too
                answer(answered.resp(), Jjq.toJsonLine(((JqObject) message).with("id", answered.id())));
            }
        }

        /**
         * Drop the oldest message kept for a stream not yet opened. A request among them would never
         * be answered, so isx mcp is sent an error for it, as for a response refused ({@link #respond}).
         */
        private void dropOldest() {
            var dropped = buffered.poll();
            if (dropped.askId() != null && asked.remove(dropped.askId().toJsonString())) {
                enqueue(error(dropped.askId(), "the isx proxy dropped this request: the client had not opened"
                        + " its stream, and newer messages took its place"));
            }
        }

        synchronized void keepalive() {
            pending.values().forEach(p -> send(p.resp(), comment("keepalive"), false));
            if (stream != null) send(stream, comment("keepalive"), false);
        }

        private synchronized void exited(String exitCode) {
            ended = true;
            // Blocked on the queue otherwise, holding this session for the proxy's lifetime.
            stdinPump.interrupt();
            sessions.remove(instance, this);
            ending.remove(instance, this);
            ProxyLog.info("MCP session for " + instance + " ended (isx mcp exit "
                    + exitCode + ")");
            pending.values().forEach(p -> answer(p.resp(), error(p.id(), "isx mcp ended before answering; initialize again")));
            pending.clear();
            clientIds.clear();
            asked.clear();
            buffered.clear();
            toChild.clear();
            queuedBytes = 0;
            if (stream != null) send(stream, null, true);
            stream = null;
        }

        /** The guest's {@code key} as the host's log may show it: an id may be megabytes long. */
        private static String shortId(String key) {
            if (key.length() <= 40) return key;
            int end = Character.isHighSurrogate(key.charAt(39)) ? 39 : 40;
            return key.substring(0, end) + "... (" + key.length() + " chars)";
        }

        /** The {@code notifications/cancelled} a client sends for request {@code id}. */
        private static byte[] cancellation(long id) {
            var params = JqObject.builder(2).put("requestId", id)
                    .put("reason", "the client closed the connection it waited on").build();
            return Jjq.toJsonLine(JqObject.builder(3).put("jsonrpc", "2.0").put("method", "notifications/cancelled")
                    .put("params", params).build());
        }

        private static byte[] error(JqValue id, String message) {
            var error = JqObject.builder(2).put("code", (long) -32603).put("message", message).build();
            return Jjq.toJsonLine(JqObject.builder(3).put("jsonrpc", "2.0").put("id", id).put("error", error).build());
        }

        private static void answer(HttpServerResponse resp, byte[] line) {
            try {
                if (!resp.ended() && !resp.closed()) beginEventStream(resp);
            } catch (IllegalStateException ignored) {
                return;
            }
            send(resp, event(line), true);
        }
    }
}
