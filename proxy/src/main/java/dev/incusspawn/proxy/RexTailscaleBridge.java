package dev.incusspawn.proxy;

import dev.incusspawn.config.RexConfig;
import dev.incusspawn.incus.BridgeAddress;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusEventStream;
import dev.incusspawn.tailscale.RexBridgeState;
import dev.incusspawn.tailscale.TailscaleBridgeSetup;
import dev.incusspawn.tailscale.TailscaleCertificate;
import dev.incusspawn.tailscale.TailscaleClient;
import dev.incusspawn.tailscale.TailscaleStatus;
import dev.incusspawn.tailscale.TailscaleUnavailable;
import io.hyperfoil.tools.jjq.value.JqValues;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Each running {@code rex} instance's Rex server, served at the host's Tailscale address to the
 * host owner's other devices (#3393, design/proxy.md "The Rex bridge over Tailscale").
 *
 * <p>One TCP listener per instance and Tailscale address, never a wildcard address. Its port is
 * the range's first port plus the instance's position in the bridge's subnet: that address is
 * already unique per instance and chosen under a lock, so nothing is allocated, stamped or written
 * for the port, and it stays the same across a stop and a start.
 *
 * <p>Per connection, in this order: the caller, from its source address alone and before any of
 * its bytes are read ({@link TailscaleClient#admits}, fail closed); then TLS with the host's
 * Tailscale certificate; then the guest, through one exec of a constant command. The bytes pass
 * through unread, and the stream ends when either side ends: no half-close is promised.
 *
 * <p>A connection never starts an instance, and nothing the caller or the guest sends chooses the
 * instance or the command: the port the connection arrived on does. The listing is the registry's;
 * Incus's lifecycle events say when to read it again, and only while the host's Tailscale runs.
 */
final class RexTailscaleBridge {

    /**
     * The guest half of one connection: returns once the guest's side has ended, with the relay
     * command's exit code, or {@link #NO_EXIT} where it did not exit by itself.
     */
    interface GuestRelay {
        int NO_EXIT = -1;

        int relay(String instance, InputStream fromClient, OutputStream toClient) throws IOException;
    }

    /** The shell's exit code for a command it cannot find. */
    static final int COMMAND_NOT_FOUND = 127;

    /**
     * At most this many connections are relayed at once, all instances together; the next waits.
     * On a Mac each holds five of the VM tunnel's 192 connections (its stdin stays open beside its
     * {@code /wait}), which every isx command shares (design/macos-and-vms.md "The launcher's
     * relay"): 24 hold 120, so a Rex client waits before {@code isx shell} ever does.
     */
    static final int MAX_CONNECTIONS = 24;

    /**
     * At most this many accepted connections wait for their caller check and handshake at once;
     * the next is closed at once, so a burst of connections costs at most this many status reads.
     */
    static final int MAX_PENDING = 32;

    /** How long a TLS handshake may take: a client that sends nothing is closed. */
    static final int HANDSHAKE_MILLIS = 15_000;

    /** How often the listeners are checked against the registry's listing without an event. */
    static final long TICK_MILLIS = 30_000;

    /** How long after a failed look at Tailscale the next one waits, unless a reload asks sooner. */
    static final long RETRY_MILLIS = 60_000;

    /**
     * How long after a renewal that brought no newer certificate the next one waits: tailscaled
     * may renew days later than {@link TailscaleCertificate#refreshDue} says.
     */
    static final long RENEWAL_RETRY_MILLIS = 3_600_000;

    /**
     * How long a connection past the cap waits for another to end. Bounded, since a client that
     * gave up is not noticed while it waits, and would hold its socket until a slot came free.
     */
    static final long SLOT_WAIT_MILLIS = 15_000;

    /** How long a listing the events asked for may take before the listeners are checked anyway. */
    static final long LISTING_WAIT_MILLIS = 5_000;

    /** How long a lifecycle event waits for others of the same burst before the listing is read. */
    static final long EVENT_COALESCE_MILLIS = 250;

    /** How long a lost event subscription waits before it is opened again; each failure in a row doubles it. */
    static final long EVENTS_RETRY_MILLIS = 5_000;

    /**
     * The longest wait between two tries to subscribe: each is a new stream over the macOS tunnel,
     * where closed ones can linger until reaped, and the ticks read the listing meanwhile.
     */
    static final long EVENTS_RETRY_MAX_MILLIS = 300_000;

    /** A subscription that lasted this long starts the waits over. */
    static final long EVENTS_HEALTHY_MILLIS = 60_000;

    /** The lifecycle actions after which the running {@code rex} instances may differ. */
    static final Set<String> RELEVANT_ACTIONS = Set.of("instance-started", "instance-stopped",
            "instance-shutdown", "instance-restarted", "instance-deleted", "instance-renamed",
            "instance-updated", "instance-paused", "instance-resumed", "instance-restored");

    private final TailscaleClient tailscale;
    private final GuestRelay guest;
    private final Supplier<List<InstanceRegistry.RexTarget>> targets;
    private final Runnable refreshListing;
    private final Supplier<Optional<CidrUtils.Cidr>> subnet;
    /** Opens Incus's lifecycle events, or null where nothing should be watched (tests). */
    private final Supplier<IncusEventStream> events;
    /** Whether the registry's last listing failed or hangs, so its targets may be stale. */
    private final java.util.function.BooleanSupplier listingUnavailable;
    /** Which source addresses are asked about at all: Tailscale's ranges, before any LocalAPI call. */
    private final Predicate<InetAddress> sources;

    private final int maxConnections;
    private final long slotWaitMillis;
    private final Semaphore connections;
    private final Semaphore pending = new Semaphore(MAX_PENDING);
    /** Wakes the worker: a reload, an event, a stop. */
    private final Semaphore wake = new Semaphore(0);

    // Guarded by this
    private RexConfig config = RexConfig.DEFAULT;
    private boolean stopped;
    private boolean started;
    /** A reload asked: look at Tailscale again. */
    private boolean lookAgain = true;
    /** A reload asked: ask for the certificate again, which also reads the status again. */
    private boolean certificateAgain = true;
    /** When asking for the certificate last failed, so a failure is asked again only every {@link #RETRY_MILLIS}. */
    private long certificateFailedMillis = Long.MIN_VALUE / 2;
    /** When the certificate was last fetched, so a renewal that is due is asked for only every {@link #RENEWAL_RETRY_MILLIS}. */
    private long certificateFetchedMillis = Long.MIN_VALUE / 2;
    /** Whether the last look got no answer while Tailscale was up: the next such look closes the listeners. */
    private boolean lookFailed;
    /** An event asked: read the listing before the listeners are checked. */
    private boolean listingWanted = true;
    private long lastLookMillis;
    private boolean tailscaleUp;
    private Served served;
    private CidrUtils.Cidr bridgeSubnet;
    /** The targets outside the subnet that last made it be read again, so they do not again. */
    private List<String> rereadFor = List.of();
    private final Map<Key, Listener> listeners = new LinkedHashMap<>();
    /** Listeners that could not be bound, with why; each is warned about once until it binds. */
    private final Map<Key, String> unbound = new LinkedHashMap<>();
    /** What was said once and not repeated: an unavailable reason, an instance out of range. */
    private final Set<String> said = new HashSet<>();

    /** The status the last look read while Tailscale was up, or null. */
    private TailscaleStatus lastStatus;
    /** Where {@link RexBridgeState} is published, or null where nothing is (tests). */
    private Path stateFile;
    /** Whether the last ask for the certificate got none: no URL is published until one does. */
    private boolean certificateRefused;
    /** The status the certificate was refused under, so a stop or a failed look that forgets the last one clears nothing. */
    private TailscaleStatus refusedUnder;
    /** What was last published, so an unchanged check writes nothing; null when nothing is. */
    private RexBridgeState published;
    /** Whether the file may hold a state this process did not write: cleared once, at the first check. */
    private boolean publishedUnknown = true;
    /** Held by each {@link #publish} through its write. */
    private final Object publishing = new Object();

    private Thread worker;
    private volatile IncusEventStream openEvents;
    private Thread eventReader;

    /** The certificate and status a listener serves with, replaced whole on a refresh. */
    record Served(TailscaleStatus status, TailscaleCertificate certificate, SSLContext tls) {}

    /**
     * One listener: an instance's port on one of the host's Tailscale addresses. {@code bridged}
     * is the instance's address on the bridge, which a connection checks against the listing again.
     */
    record Key(String instance, String bridged, InetAddress address, int port) {
        @Override
        public String toString() {
            return instance + " at " + endpoint(address, port);
        }
    }

    RexTailscaleBridge(TailscaleClient tailscale, GuestRelay guest,
                       Supplier<List<InstanceRegistry.RexTarget>> targets,
                       Runnable refreshListing, Supplier<Optional<CidrUtils.Cidr>> subnet,
                       Supplier<IncusEventStream> events, Predicate<InetAddress> sources,
                       java.util.function.BooleanSupplier listingUnavailable) {
        this(tailscale, guest, targets, refreshListing, subnet, events, sources, listingUnavailable, MAX_CONNECTIONS);
    }

    /** Tests only: a cap of {@code maxConnections}. */
    RexTailscaleBridge(TailscaleClient tailscale, GuestRelay guest,
                       Supplier<List<InstanceRegistry.RexTarget>> targets,
                       Runnable refreshListing, Supplier<Optional<CidrUtils.Cidr>> subnet,
                       Supplier<IncusEventStream> events, Predicate<InetAddress> sources,
                       java.util.function.BooleanSupplier listingUnavailable, int maxConnections) {
        this(tailscale, guest, targets, refreshListing, subnet, events, sources, listingUnavailable,
                maxConnections, SLOT_WAIT_MILLIS);
    }

    /** Tests only: a cap of {@code maxConnections}, past which a connection waits {@code slotWaitMillis}. */
    RexTailscaleBridge(TailscaleClient tailscale, GuestRelay guest,
                       Supplier<List<InstanceRegistry.RexTarget>> targets,
                       Runnable refreshListing, Supplier<Optional<CidrUtils.Cidr>> subnet,
                       Supplier<IncusEventStream> events, Predicate<InetAddress> sources,
                       java.util.function.BooleanSupplier listingUnavailable, int maxConnections, long slotWaitMillis) {
        this.slotWaitMillis = slotWaitMillis;
        this.maxConnections = maxConnections;
        this.listingUnavailable = listingUnavailable;
        this.connections = new Semaphore(maxConnections, true);
        this.sources = sources;
        this.tailscale = tailscale;
        this.guest = guest;
        this.targets = targets;
        this.refreshListing = refreshListing;
        this.subnet = subnet;
        this.events = events;
    }

    /**
     * The bridge for this host: the host's Tailscale, the registry's listing, and each connection
     * relayed by {@link #execRelay} through {@code incus}.
     */
    static RexTailscaleBridge forHost(IncusClient incus, dev.incusspawn.proxy.InstanceRegistry registry) {
        var bridge = new RexTailscaleBridge(TailscaleClient.forHost(), execRelay(incus), registry::rexTargets,
                () -> registry.refreshAfterNow(LISTING_WAIT_MILLIS),
                () -> BridgeAddress.read(incus).map(BridgeAddress::subnet),
                incus::openLifecycleEvents, RexTailscaleBridge::inTailscaleRanges, registry::listingUnavailable);
        bridge.publishTo(dev.incusspawn.Environment.rexBridgeStateFile());
        return bridge;
    }

    /** Publish what the bridge serves at {@code file} ({@link RexBridgeState}), for isx to show each instance's URL. */
    synchronized void publishTo(Path file) {
        stateFile = file;
    }

    /**
     * Publish {@code state}, or delete what was published when it is null: only on a change, so a
     * periodic check writes nothing. A failure is logged once and tried again at the next check.
     */
    private void publish(RexBridgeState state) {
        // One publish at a time, decided and written together: a check's write that passed the
        // stopped test before a stop must end before the stop's delete, never after it
        synchronized (publishing) {
            publishLocked(state);
        }
    }

    private void publishLocked(RexBridgeState state) {
        Path file;
        synchronized (this) {
            file = stateFile;
            // A check that ends after the stop changes nothing the next proxy would not
            if (stopped) return;
            if (file == null || !publishedUnknown && java.util.Objects.equals(published, state)) return;
        }
        try {
            if (state == null) {
                RexBridgeState.clear(file);
            } else {
                state.write(file);
            }
            synchronized (this) {
                published = state;
                publishedUnknown = false;
                said.remove("publish");
            }
        } catch (IOException | RuntimeException e) {
            sayOnce("publish", "Rex bridge: could not record what it serves for isx: " + e.getMessage());
        }
    }

    /** What the bridge serves for {@code status} and the bridge's subnet, or null when it serves nothing. */
    private static RexBridgeState stateOf(TailscaleStatus status, CidrUtils.Cidr subnet, RexConfig rex) {
        if (status == null || subnet == null || !status.ownedByUser() || !status.httpsEnabled()) return null;
        try {
            return new RexBridgeState(status.dnsName(), subnet, rex.ports());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Whether {@code caller} is in the ranges Tailscale gives its nodes: 100.64.0.0/10 and
     * fd7a:115c:a1e0::/48. Only such a caller is asked about, so a LAN peer that reaches a
     * Tailscale address costs no LocalAPI call.
     */
    static boolean inTailscaleRanges(InetAddress caller) {
        var bytes = caller.getAddress();
        if (bytes.length == 4) {
            return (bytes[0] & 0xff) == 100 && (bytes[1] & 0xc0) == 64;
        }
        if (bytes.length == 16) {
            // An IPv4-mapped IPv6 address is the IPv4 caller it maps
            var mapped = true;
            for (int i = 0; i < 10; i++) mapped &= bytes[i] == 0;
            if (mapped && (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff) {
                return (bytes[12] & 0xff) == 100 && (bytes[13] & 0xc0) == 64;
            }
            return (bytes[0] & 0xff) == 0xfd && (bytes[1] & 0xff) == 0x7a && (bytes[2] & 0xff) == 0x11
                    && (bytes[3] & 0xff) == 0x5c && (bytes[4] & 0xff) == 0xa1 && (bytes[5] & 0xff) == 0xe0;
        }
        return false;
    }

    /** What runs in the guest for each connection: a constant, never a value of the caller's or the guest's. */
    static final List<String> GUEST_COMMAND = List.of("socat", "-", "UNIX-CONNECT:/run/user/1000/rex/server.sock");
    static final int GUEST_UID = 1000;
    static final String GUEST_HOME = "/home/agentuser";

    /**
     * One exec of {@link #GUEST_COMMAND} as the guest's user, its standard input and output the
     * connection's. {@code socat} exits once the Rex server ends the stream, which {@code ncat}
     * does not while its input stays open (#3393's measurements).
     */
    static GuestRelay execRelay(IncusClient incus) {
        return (instance, fromClient, toClient) -> dev.incusspawn.incus.GuestExec.in(incus, instance)
                .unbounded("a Rex connection lasts as long as its client keeps it")
                .as(GUEST_UID, GUEST_UID, GUEST_HOME, GUEST_COMMAND.toArray(String[]::new))
                .piped(fromClient, toClient, OutputStream.nullOutputStream()) instanceof dev.incusspawn.incus.GuestExec.Outcome.Exited exited
                ? exited.code() : GuestRelay.NO_EXIT;
    }

    /** Serve as {@code rex:} in config.yaml says; a reload looks at Tailscale again. */
    synchronized void configure(RexConfig rex) {
        config = rex;
        lookAgain = true;
        certificateAgain = true;
        // A reload may be what made a certificate possible, so the next new instance is shown its URL
        certificateRefused = false;
        refusedUnder = null;
        // A moved bridge restarts the proxy on Linux; read it again anyway, it costs one request
        bridgeSubnet = null;
        wake.release();
    }

    /** Start the worker that keeps the listeners in step; nothing listens before it. */
    synchronized void start() {
        if (stopped || started) return;
        started = true;
        worker = Thread.ofVirtual().name("rex-bridge").start(this::work);
    }

    /** Close every listener, connection and subscription; nothing listens again after it. */
    void stop() {
        Thread running;
        List<Listener> closing;
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            running = worker;
            stopWatching();
            closing = new ArrayList<>(listeners.values());
            listeners.clear();
            unbound.clear();
            served = null;
        }
        closeAll(closing);
        // The file stays: a restart serves the same again, and deleting it would make every start
        // in between edit Rex's hosts down to ssh:// and back (design/proxy.md)
        wake.release();
        if (running != null) {
            // A listener the worker detached just before is still closed, but this cuts short the
            // wait for its acceptor: the proxy exits after stop(), which frees the port anyway
            running.interrupt();
            try {
                running.join(java.time.Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The listeners open now, for tests and the log. */
    synchronized Set<Key> listening() {
        return Set.copyOf(listeners.keySet());
    }

    /** Whether a connection past the cap waits for another to end, for tests. */
    boolean connectionWaits() {
        return connections.hasQueuedThreads();
    }

    /** Whether an event stream is open now, for tests. */
    synchronized boolean watchingEvents() {
        return openEvents != null;
    }

    /** Whether {@code key} was said already, for tests. */
    synchronized boolean said(String key) {
        return said.contains(key);
    }

    /** The listeners that could not be bound, with why. */
    synchronized Map<Key, String> unbound() {
        return Map.copyOf(unbound);
    }

    /** Check the listeners now: what an event or a reload does, run on the caller's thread (tests). */
    void reconcileNow() {
        boolean wantListing;
        synchronized (this) {
            if (stopped) return;
            wantListing = listingWanted;
            listingWanted = false;
        }
        if (wantListing) refreshListingQuietly();
        reconcile(System.currentTimeMillis());
    }

    private void work() {
        while (true) {
            synchronized (this) {
                if (stopped) return;
            }
            try {
                reconcileNow();
            } catch (RuntimeException e) {
                ProxyLog.warn("Rex bridge: could not check its listeners: " + e.getMessage());
            }
            try {
                if (wake.tryAcquire(TICK_MILLIS, TimeUnit.MILLISECONDS)) {
                    // A burst of events, such as a start's, is one listing
                    Thread.sleep(EVENT_COALESCE_MILLIS);
                    wake.drainPermits();
                } else {
                    tickWithoutEvent();
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * A tick no event woke: while Tailscale runs and no event stream is open, the tick reads the
     * listing itself, so an instance started or stopped while the stream is down is still seen.
     * After a failed listing too: new connections are refused until one succeeds, and no event may come.
     */
    synchronized void tickWithoutEvent() {
        if (tailscaleUp && (openEvents == null || listingUnavailable.getAsBoolean())) listingWanted = true;
    }

    private void refreshListingQuietly() {
        try {
            refreshListing.run();
        } catch (RuntimeException e) {
            ProxyLog.warn("Rex bridge: could not read the instance listing: " + e.getMessage());
        }
    }

    /** Bring the listeners in step with the config, the host's Tailscale and the listing. */
    void reconcile(long nowMillis) {
        RexConfig rex;
        boolean look;
        synchronized (this) {
            if (stopped) return;
            rex = config;
            // While it runs, every check reads it again: the caller check needs the host's current
            // status, since a host tagged or signed out since the certificate must admit nobody
            look = lookAgain || tailscaleUp || nowMillis - lastLookMillis >= RETRY_MILLIS;
            // Taken with the config it goes with, so a reload during this check asks for another look
            lookAgain = false;
        }
        if (rex.tailscale() == RexConfig.Tailscale.OFF) {
            List<Listener> closing;
            synchronized (this) {
                tailscaleUp = false;
                served = null;
                stopWatching();
                closing = detachEverything();
            }
            closeAll(closing);
            publish(null);
            return;
        }
        if (look) lookAtTailscale(rex, nowMillis);
        List<Listener> downClosing = List.of();
        synchronized (this) {
            if (stopped) return;
            if (!tailscaleUp) {
                stopWatching();
                downClosing = detachEverything();
            }
        }
        closeAll(downClosing);
        TailscaleStatus status;
        synchronized (this) {
            status = tailscaleUp ? lastStatus : null;
            if (status != null) startWatching();
        }
        if (status == null) {
            publish(null);
            return;
        }
        var relayed = relayedTargets();
        if (relayed.isEmpty()) {
            // Nothing to serve: Tailscale is not asked for its certificate, so no name is published.
            // What a first instance would be served at is, so its first start can show its URL
            closeEverything();
            // Not after the certificate was refused: the first instance would be shown a URL that
            // closes once it runs, and Rex edited each time it stops and starts
            boolean refused;
            synchronized (this) {
                refused = certificateRefused;
            }
            publish(refused ? null : stateOf(status, subnet(), rex));
            return;
        }
        Served current;
        boolean ask;
        boolean renewal;
        synchronized (this) {
            var now = Instant.ofEpochMilli(nowMillis);
            renewal = served != null && !certificateAgain;
            // Asked again past two thirds of its life, where tailscaled renews it
            var due = !renewal || served.certificate().refreshDue(now);
            current = renewal && now.isBefore(served.certificate().notAfter()) ? served : null;
            ask = due && (certificateAgain || nowMillis - certificateFailedMillis >= RETRY_MILLIS
                    && (current == null || nowMillis - certificateFetchedMillis >= RENEWAL_RETRY_MILLIS));
            // Taken here, so a reload while the certificate is fetched asks again
            if (ask) certificateAgain = false;
        }
        if (ask) current = prepare(rex, nowMillis);
        if (current == null) {
            closeEverything();
            publish(null);
            return;
        }
        var read = subnet();
        var cidr = read;
        var outside = read == null ? null : relayed.stream().map(InstanceRegistry.RexTarget::address)
                .filter(address -> !inSubnet(address, read)).sorted().toList();
        if (outside != null && !outside.isEmpty()) {
            // On a Mac a moved bridge does not restart the proxy: a target outside the subnet read
            // before is the sign, so it is read again, once for each such set of addresses
            boolean again;
            synchronized (this) {
                again = !outside.equals(rereadFor);
                if (again) {
                    rereadFor = outside;
                    if (bridgeSubnet == read) bridgeSubnet = null;
                }
            }
            if (again) cidr = subnet();
        }
        if (cidr == null) {
            // No port can be computed, so none the listeners hold may still be the right one
            closeEverything();
            publish(null);
            return;
        }
        publish(stateOf(current.status(), cidr, rex));
        var wanted = new LinkedHashMap<Key, InstanceRegistry.RexTarget>();
        for (var target : relayed) {
            var port = port(rex.ports(), cidr, target.address());
            if (port.isEmpty()) {
                sayOnce("range:" + target.instanceName() + ":" + target.address(),
                        "Rex bridge: no port for " + target.instanceName() + " (" + target.address()
                                + "): its position in the bridge's subnet is beyond rex.tailscale-port-range " + rex.ports());
                continue;
            }
            for (var address : current.status().addresses()) {
                wanted.put(new Key(target.instanceName(), target.address(), address, port.getAsInt()), target);
            }
        }
        listen(wanted.keySet());
    }

    /** The relayed targets, saying once of each instance that has no relay program yet. */
    private List<InstanceRegistry.RexTarget> relayedTargets() {
        var relayed = new ArrayList<InstanceRegistry.RexTarget>();
        for (var target : targets.get()) {
            if (target.relays()) {
                relayed.add(target);
            } else {
                sayOnce("relay:" + target.instanceName(), "Rex bridge: not serving " + target.instanceName()
                        + ", which was built before isx's rex tool installed socat; rebuild its template to serve it");
            }
        }
        return relayed;
    }

    /** Whether the host's Tailscale runs, read without asking for anything else. */
    private void lookAtTailscale(RexConfig rex, long nowMillis) {
        boolean up;
        TailscaleStatus status = null;
        try {
            status = tailscale.status();
            up = status.running() && !status.addresses().isEmpty();
            if (!up) sayUnavailable(rex, TailscaleUnavailable.Reason.STOPPED, TailscaleUnavailable.Reason.STOPPED.why());
        } catch (TailscaleUnavailable e) {
            up = false;
            var noAnswer = e.reason() == TailscaleUnavailable.Reason.UNREACHABLE
                    || e.reason() == TailscaleUnavailable.Reason.FAILED;
            if (noAnswer && keptThroughFailedLook(nowMillis)) return;
            sayUnavailable(rex, e.reason(), e.getMessage());
        } catch (RuntimeException e) {
            up = false;
            if (keptThroughFailedLook(nowMillis)) return;
            sayUnavailable(rex, TailscaleUnavailable.Reason.FAILED, e.getMessage());
        }
        synchronized (this) {
            tailscaleUp = up;
            if (up && (lastStatus == null || !status.dnsName().isEmpty())) {
                // A status other than the one the certificate was refused under, such as HTTPS turned
                // on for the tailnet, may make one possible; a Tailscale restart or a sleep does not
                if (certificateRefused && !status.equals(refusedUnder)) {
                    certificateRefused = false;
                    refusedUnder = null;
                }
                lastStatus = status;
            }
            if (!up) lastStatus = null;
            lookFailed = false;
            lastLookMillis = nowMillis;
            if (!up) {
                served = null;
            } else if (served != null && !status.dnsName().isEmpty()
                    && !served.status().dnsName().equals(status.dnsName())) {
                // The host was renamed: its certificate is for a name no client asks for any more.
                // A status with no name is not a rename, or one such answer would end every session
                served = null;
                certificateAgain = true;
            } else if (served != null && !status.dnsName().isEmpty()) {
                served = new Served(status, served.certificate(), served.tls());
            }
            // A status with no name keeps the one served, so the next named status, which is the
            // same name, is not taken for a rename
        }
    }

    /**
     * Whether what is served stays through one look that got no answer, such as a status that timed
     * out under load: closing would end every open connection. No caller is admitted on it, since
     * {@link #admits} asks for the status itself. A second in a row closes everything.
     */
    private synchronized boolean keptThroughFailedLook(long nowMillis) {
        if (!tailscaleUp || lookFailed) return false;
        lookFailed = true;
        lastLookMillis = nowMillis;
        return true;
    }

    /** Ask for the certificate: {@link TailscaleBridgeSetup#prepare} reads the status again. */
    private Served prepare(RexConfig rex, long nowMillis) {
        var outcome = TailscaleBridgeSetup.prepare(rex.tailscale(), tailscale);
        Served ready = null;
        switch (outcome) {
            case TailscaleBridgeSetup.Ready r -> {
                try {
                    ready = new Served(r.status(), r.certificate(), tlsContext(r.certificate()));
                    var before = currentServed();
                    // The certificate already served published nothing now, where Tailscale cannot say so
                    var same = before != null && before.certificate().leaf().equals(r.certificate().leaf());
                    if (!same) r.published().ifPresent(name -> ProxyLog.info("Rex bridge: created the Tailscale certificate for "
                            + name + ", which publishes that name to certificate transparency logs"));
                    synchronized (this) {
                        said.removeIf(s -> s.startsWith("unavailable:"));
                    }
                } catch (GeneralSecurityException | IOException e) {
                    sayUnavailable(rex, TailscaleUnavailable.Reason.FAILED, "the certificate could not be used: " + e.getMessage());
                }
            }
            case TailscaleBridgeSetup.Unavailable u -> sayUnavailable(rex, u.reason(), u.detail());
            case TailscaleBridgeSetup.Off off -> { }
        }
        synchronized (this) {
            if (ready != null) {
                certificateFetchedMillis = nowMillis;
            } else {
                certificateFailedMillis = nowMillis;
                // A renewal or a reload's ask that failed keeps serving the certificate it was to
                // replace, while it lasts, rather than closing every listener and connection
                var previous = served;
                if (previous != null && Instant.ofEpochMilli(nowMillis).isBefore(previous.certificate().notAfter())) {
                    return previous;
                }
            }
            served = ready;
            certificateRefused = ready == null;
            refusedUnder = certificateRefused ? lastStatus : null;
        }
        return ready;
    }

    /** Said once per reason: a warning under {@code rex.tailscale: true}, a log line under {@code auto}. */
    private void sayUnavailable(RexConfig rex, TailscaleUnavailable.Reason reason, String detail) {
        var line = "Rex bridge: not serving at the host's Tailscale address: " + detail;
        synchronized (this) {
            if (!said.add("unavailable:" + reason)) return;
        }
        if (rex.tailscale() == RexConfig.Tailscale.ON) {
            ProxyLog.warn(line);
        } else {
            ProxyLog.info(line);
        }
    }

    /**
     * The guest has no {@code socat} although its build stamp names it: a child built on a parent
     * layer that installed {@code rex} before the tool did. Warned once per instance.
     */
    private void noRelayProgram(String instance) {
        synchronized (this) {
            if (!said.add("no-socat:" + instance)) return;
        }
        ProxyLog.warn("Rex bridge: " + instance + " has no socat, so its Rex connections close at once",
                "Rebuild its template and every parent that installs rex, so the rex tool installs socat.");
    }

    private void sayOnce(String key, String line) {
        synchronized (this) {
            if (!said.add(key)) return;
        }
        ProxyLog.info(line);
    }

    private CidrUtils.Cidr subnet() {
        synchronized (this) {
            if (bridgeSubnet != null) return bridgeSubnet;
        }
        try {
            var read = subnet.get().orElse(null);
            if (read == null) {
                sayOnce("subnet", "Rex bridge: the bridge's subnet could not be read, so no port can be computed");
                return null;
            }
            synchronized (this) {
                bridgeSubnet = read;
            }
            return read;
        } catch (RuntimeException e) {
            sayOnce("subnet", "Rex bridge: the bridge's subnet could not be read: " + e.getMessage());
            return null;
        }
    }

    private static boolean inSubnet(String address, CidrUtils.Cidr subnet) {
        try {
            return CidrUtils.isInSubnet(address, subnet);
        } catch (IllegalArgumentException notIpv4) {
            return false;
        }
    }

    /** {@link RexBridgeState#port(RexConfig.PortRange, CidrUtils.Cidr, String)}: the one rule isx shows URLs by too. */
    static OptionalInt port(RexConfig.PortRange range, CidrUtils.Cidr subnet, String address) {
        return RexBridgeState.port(range, subnet, address);
    }

    /** A server context over the certificate, TLS 1.2 and 1.3 only. */
    static SSLContext tlsContext(TailscaleCertificate certificate) throws GeneralSecurityException, IOException {
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        var password = new char[0];
        store.setKeyEntry("tailscale", certificate.key(), password,
                certificate.chain().toArray(X509Certificate[]::new));
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        var context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    // ---- listeners ----

    /** Hook invoked just before detached listeners are closed; tests use it to pause teardown. */
    volatile Runnable beforeCloseAll = () -> {};

    /** Listen on exactly {@code wanted}: close the others with their connections, bind the new ones. */
    private void listen(Set<Key> wanted) {
        List<Listener> removed;
        synchronized (this) {
            if (stopped) return;
            removed = new ArrayList<>();
            for (var it = listeners.entrySet().iterator(); it.hasNext(); ) {
                var entry = it.next();
                if (wanted.contains(entry.getKey())) continue;
                removed.add(entry.getValue());
                it.remove();
                ProxyLog.info("Rex bridge: no longer serving " + entry.getKey());
            }
            unbound.keySet().retainAll(wanted);
        }
        // Outside the monitor: closeAll waits up to 5 s in all for the acceptors, and active
        // listeners take this monitor in currentServed() for every incoming TLS connection.
        closeAll(removed);
        synchronized (this) {
            if (stopped) return;
            for (var key : wanted) {
                if (listeners.containsKey(key)) continue;
                try {
                    listeners.put(key, bind(key));
                    unbound.remove(key);
                    ProxyLog.info("Rex bridge: serving " + key);
                } catch (IOException | RuntimeException e) {
                    var why = String.valueOf(e.getMessage());
                    if (unbound.put(key, why) == null) {
                        ProxyLog.warn("Rex bridge: could not serve " + key.instance() + "'s Rex on port " + key.port()
                                + " of " + key.address().getHostAddress() + ": " + why,
                                "Another program may hold that port; the other instances are unaffected.");
                    }
                }
            }
        }
    }

    /** Detach every listener, keeping what is said; called under the lock, closed outside it. */
    private List<Listener> detachEverything() {
        if (listeners.isEmpty() && unbound.isEmpty()) return List.of();
        listeners.keySet().forEach(key -> ProxyLog.info("Rex bridge: no longer serving " + key));
        var closing = new ArrayList<>(listeners.values());
        listeners.clear();
        unbound.clear();
        return closing;
    }

    /** Detach every listener under the lock and close them outside it; never called holding the lock. */
    private void closeEverything() {
        List<Listener> closing;
        synchronized (this) {
            closing = detachEverything();
        }
        closeAll(closing);
    }

    /** Close {@code closing}, waiting up to 5 s for all of them together; never called holding the lock. */
    private void closeAll(List<Listener> closing) {
        if (closing.isEmpty()) return;
        beforeCloseAll.run();
        closing.forEach(Listener::beginClose);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        closing.forEach(listener -> listener.awaitClosed(deadline));
    }

    private Listener bind(Key key) throws IOException {
        var server = new ServerSocket();
        try {
            server.bind(new InetSocketAddress(key.address(), key.port()));
        } catch (IOException | RuntimeException e) {
            server.close();
            throw e;
        }
        var listener = new Listener(key, server);
        listener.acceptor = Thread.ofVirtual().name("rex-bridge-" + key.port()).start(listener::accept);
        return listener;
    }

    private static String endpoint(InetAddress address, int port) {
        var host = address.getHostAddress();
        return (address instanceof java.net.Inet6Address ? "[" + host + "]" : host) + ":" + port;
    }

    /** One listener's server socket and the connections it accepted. */
    private final class Listener {
        private final Key key;
        private final ServerSocket server;
        /**
         * The accepted sockets, never their TLS layers: closing an {@code SSLSocket} from another
         * thread can wait for its reader, while closing the socket under it wakes that reader.
         */
        private final Set<Socket> open = ConcurrentHashMap.newKeySet();
        private volatile boolean closed;
        private volatile Thread acceptor;

        Listener(Key key, ServerSocket server) {
            this.key = key;
            this.server = server;
        }

        void accept() {
            while (!closed) {
                Socket socket;
                try {
                    socket = server.accept();
                } catch (IOException e) {
                    if (closed) return;
                    ProxyLog.warn("Rex bridge: " + key + " could not accept: " + e.getMessage());
                    try {
                        Thread.sleep(1_000);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                    continue;
                }
                if (!sources.test(socket.getInetAddress()) || !pending.tryAcquire()) {
                    // Outside Tailscale's ranges, or too many waiting for their check: closed
                    // before a byte is read or Tailscale is asked anything
                    ProxyLog.trace("Rex bridge: closed " + socket.getInetAddress().getHostAddress() + " on " + key);
                    closeQuietly(socket);
                    continue;
                }
                open.add(socket);
                if (closed) {
                    pending.release();
                    open.remove(socket);
                    closeQuietly(socket);
                    return;
                }
                Thread.ofVirtual().name("rex-bridge-" + key.port() + "-conn").start(() -> serve(socket));
            }
        }

        private void serve(Socket socket) {
            SSLSocket tls = null;
            var waiting = true;
            try {
                // The caller first, from its address alone: none of its bytes reach the TLS stack
                // until Tailscale names it the host owner's other device. The host's status is read
                // for each connection, so a host tagged or signed out since admits nobody at once
                var current = currentServed();
                if (current == null || !admits(socket.getInetAddress())) {
                    ProxyLog.trace("Rex bridge: refused " + socket.getInetAddress().getHostAddress() + " on " + key);
                    return;
                }
                tls = handshake(socket, current.tls());
                pending.release();
                waiting = false;
                if (closed) return;
                // Timed, even with no wait: the untimed tryAcquire takes a freed permit ahead of the
                // connections already waiting on the fair semaphore, which then wait out their time
                if (!connections.tryAcquire(0, TimeUnit.MILLISECONDS)) {
                    ProxyLog.info("Rex bridge: " + maxConnections + " connections are relayed already; "
                            + key.instance() + "'s waits for one to end");
                    if (!connections.tryAcquire(slotWaitMillis, TimeUnit.MILLISECONDS)) {
                        ProxyLog.trace("Rex bridge: closed a connection to " + key + " that waited too long for another to end");
                        return;
                    }
                }
                try {
                    // The listing again, just before the exec: an instance destroyed and another
                    // made under its name since the last check is not this listener's instance
                    if (!closed && stillTarget(key)
                            && guest.relay(key.instance(), tls.getInputStream(), new ClosingOutput(tls)) == COMMAND_NOT_FOUND) {
                        noRelayProgram(key.instance());
                    }
                } finally {
                    connections.release();
                }
            } catch (IOException e) {
                ProxyLog.trace("Rex bridge: a connection to " + key + " ended: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                ProxyLog.warn("Rex bridge: a connection to " + key + " failed: " + e.getMessage());
            } finally {
                if (waiting) pending.release();
                // Either side's end ends both: closing the client's ends the guest's input, and so its relay
                if (tls != null) closeQuietly(tls);
                open.remove(socket);
                closeQuietly(socket);
            }
        }

        void beginClose() {
            closed = true;
            closeQuietly(server);
            var thread = acceptor;
            if (thread != null) thread.interrupt();
        }

        void awaitClosed(long deadline) {
            var thread = acceptor;
            if (thread != null) {
                try {
                    var left = Math.max(0, deadline - System.nanoTime());
                    if (!thread.join(java.time.Duration.ofNanos(left))) {
                        ProxyLog.warn("Rex bridge: " + key + " did not stop accepting in time");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            for (var socket : new ArrayList<>(open)) closeQuietly(socket);
            open.clear();
        }
    }

    /** Whether the registry's listing still has {@code key}'s instance, at its address, served with a relay. */
    private boolean stillTarget(Key key) {
        if (listingUnavailable.getAsBoolean()) {
            // Its targets are the last good listing's: the listeners stay through a short failure,
            // but no new exec runs on what may since have been destroyed and made again
            ProxyLog.trace("Rex bridge: not relaying to " + key + " while the instance listing cannot be read");
            return false;
        }
        for (var target : targets.get()) {
            if (target.relays() && target.instanceName().equals(key.instance())
                    && target.address().equals(key.bridged())) {
                return true;
            }
        }
        ProxyLog.trace("Rex bridge: " + key + " is no longer in the listing as it was");
        return false;
    }

    /** Whether Tailscale names {@code caller} the host owner's other device now; any failure refuses. */
    private boolean admits(InetAddress caller) {
        TailscaleStatus host;
        try {
            host = tailscale.status();
        } catch (TailscaleUnavailable | RuntimeException e) {
            return false;
        }
        return host.running() && tailscale.admits(host, caller);
    }

    private synchronized Served currentServed() {
        return stopped ? null : served;
    }

    /** TLS over an admitted connection, {@code http/1.1} its one protocol, within {@link #HANDSHAKE_MILLIS}. */
    private static SSLSocket handshake(Socket socket, SSLContext context) throws IOException {
        var tls = (SSLSocket) context.getSocketFactory().createSocket(socket,
                socket.getInetAddress().getHostAddress(), socket.getPort(), true);
        tls.setUseClientMode(false);
        var parameters = tls.getSSLParameters();
        parameters.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
        parameters.setApplicationProtocols(new String[]{"http/1.1"});
        tls.setSSLParameters(parameters);
        socket.setSoTimeout(HANDSHAKE_MILLIS);
        tls.startHandshake();
        socket.setSoTimeout(0);
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        return tls;
    }

    /**
     * The client's side of the relay: a write that fails closes the connection, which ends the
     * guest's input and so its relay, rather than leaving the guest's program running for nobody.
     */
    private static final class ClosingOutput extends OutputStream {
        private final SSLSocket socket;
        private final OutputStream out;

        ClosingOutput(SSLSocket socket) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
                out.flush();
            } catch (IOException e) {
                closeQuietly(socket);
                throw e;
            }
        }
    }

    // ---- lifecycle events ----

    /** Follow Incus's lifecycle events while Tailscale runs; called under the lock. */
    private void startWatching() {
        if (events == null || eventReader != null || stopped) return;
        eventReader = Thread.ofVirtual().name("rex-bridge-events").start(this::readEvents);
    }

    /** Stop following them; called under the lock. */
    private void stopWatching() {
        var reader = eventReader;
        eventReader = null;
        var stream = openEvents;
        openEvents = null;
        if (stream != null) stream.close();
        if (reader != null) reader.interrupt();
    }

    private void readEvents() {
        var self = Thread.currentThread();
        var retry = EVENTS_RETRY_MILLIS;
        while (true) {
            var openedNanos = 0L;
            var opened = false;
            synchronized (this) {
                if (stopped || eventReader != self) return;
            }
            IncusEventStream stream = null;
            try {
                stream = events.get();
                openedNanos = System.nanoTime();
                opened = true;
                synchronized (this) {
                    if (stopped || eventReader != self) return;
                    openEvents = stream;
                    // Events may have been missed while none was open
                    listingWanted = true;
                }
                wake.release();
                String event;
                while ((event = stream.next()) != null) {
                    if (relevant(event) && (!onlyWhileServing(event) || !targets.get().isEmpty())) {
                        synchronized (this) {
                            listingWanted = true;
                        }
                        wake.release();
                    }
                }
            } catch (IOException | RuntimeException e) {
                ProxyLog.trace("Rex bridge: Incus's events ended: " + e.getMessage());
            } finally {
                if (stream != null) {
                    // None is open until the next one is: the tick reads the listing meanwhile
                    synchronized (this) {
                        if (openEvents == stream) openEvents = null;
                    }
                    stream.close();
                }
            }
            if (opened && System.nanoTime() - openedNanos >= TimeUnit.MILLISECONDS.toNanos(EVENTS_HEALTHY_MILLIS)) {
                retry = EVENTS_RETRY_MILLIS;
            }
            try {
                Thread.sleep(retry);
            } catch (InterruptedException e) {
                return;
            }
            retry = nextEventsRetry(retry);
        }
    }

    /** The wait after one of {@code millis} that another failure followed. */
    static long nextEventsRetry(long millis) {
        return Math.min(millis * 2, EVENTS_RETRY_MAX_MILLIS);
    }

    /**
     * The actions that only change an instance already running: every isx start writes stamps,
     * which Incus reports as an update, so on a host with no {@code rex} instance they would read
     * the listing for nothing. A new target always comes with a start, a resume or a rename.
     */
    static final Set<String> WHILE_SERVING_ACTIONS = Set.of("instance-updated", "instance-restored");

    /** Whether {@code event} asks for the listing only while some target exists. */
    static boolean onlyWhileServing(String event) {
        try {
            var action = JqValues.parseStrict(event).path("metadata").pathText("action", "");
            return WHILE_SERVING_ACTIONS.contains(action);
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** Whether a lifecycle event can change which {@code rex} instances run. */
    static boolean relevant(String event) {
        try {
            var action = JqValues.parseStrict(event).path("metadata").pathText("action", "");
            return RELEVANT_ACTIONS.contains(action);
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Closing: nothing to do about a failure
        }
    }
}
