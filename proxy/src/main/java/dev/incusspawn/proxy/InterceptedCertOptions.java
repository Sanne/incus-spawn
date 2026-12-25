package dev.incusspawn.proxy;

import io.vertx.core.Vertx;
import io.vertx.core.net.KeyCertOptions;

import javax.net.ssl.KeyManagerFactory;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The MITM server's certificates, chosen per SNI name.
 * <p>
 * dnsmasq's {@code address=/<domain>/} sends <em>every</em> name under an intercepted
 * domain to the proxy, at any depth, but a wildcard SAN covers exactly one label
 * (RFC 6125). A keystore holding only {@code <domain>} and {@code *.<domain>} therefore
 * cannot serve {@code results-receiver.actions.githubusercontent.com}, and Vert.x, finding
 * no alias for the SNI name, falls back to an arbitrary entry in the keystore -- which is
 * how a container came to be offered {@code *.api.openai.com} for a GitHub host (#783).
 * <p>
 * So the certificate is picked by {@link #certNameFor}: the domain itself for an exact
 * match, otherwise a wildcard for the name's parent, which is minted on first use through
 * {@link CertStore} (and so persisted like every other leaf). The MITM server runs its SSL
 * engine on worker threads ({@link MitmProxy#mitmServerOptions}), and Vert.x runs the SNI
 * mapping on a worker, so minting there does not block the event loop.
 * <p>
 * Everything else -- a name outside every intercepted domain, which DNS never sends here,
 * or a client that sends no SNI at all -- gets the default key manager, which holds
 * <em>no</em> certificate, so the handshake ends at once with {@code handshake_failure}
 * rather than presenting a certificate for somebody else's name. Refusal is expressed that
 * way, not by throwing from the mapper: Netty's SNI handler leaves the connection hanging
 * until the handshake timeout when the lookup fails. Returning {@code null} also keeps
 * Vert.x from caching an SSL context per refused name.
 */
final class InterceptedCertOptions implements KeyCertOptions {

    /**
     * Upper bound on on-demand leaves stored on the host, counted from disk so it holds
     * across reloads and restarts: {@link CertStore} never deletes a cert, and a container
     * picks the names. Each costs an RSA key generation and a file pair; ordinary traffic
     * needs a few dozen. A name already on disk is always served.
     */
    static final int MAX_ON_DEMAND_CERTS = 512;

    /**
     * Upper bound on distinct SNI names answered per server configuration. {@link #served}
     * keeps every name answered, so without this a container could grow the proxy's heap one
     * {@code rN.githubusercontent.com} at a time, all served by a single pre-minted wildcard.
     * Vert.x's own cache of an SSL context per name evicts, so it needs no bound from here
     * (docs/dev/QUARKUS-4.md D-5). A reload starts a fresh count.
     */
    static final int MAX_SERVED_NAMES = 4096;

    private static final char[] PASSWORD = "changeit".toCharArray();

    private final CertificateAuthority ca;
    private final CertStore store;
    private final Set<String> domains;
    private final KeyManagerFactory defaultFactory;
    private final ConcurrentHashMap<String, KeyManagerFactory> factories = new ConcurrentHashMap<>();
    private final Set<String> served = ConcurrentHashMap.newKeySet();
    /**
     * Why a handshake was refused. Each reason has its own {@link WarningWindow}, so a guest
     * that floods off-domain names cannot hide the two cap warnings, the only ones that tell
     * a person what to do (#3280).
     */
    enum Refusal { OFF_DOMAIN, SERVED_CAP, ON_DEMAND_CAP }

    /**
     * The key of a cap warning: its advice is the same whatever name hit the cap, so it is
     * logged once a window, and a guest cycling names cannot fill the log with it.
     */
    private static final String ONCE_A_WINDOW = "";

    /**
     * Held while a name is minted, so racing handshakes mint it once. Striped, so the locks stay a
     * fixed number: two names on one stripe only wait for each other's first mint.
     */
    private static final Object[] MINT_LOCKS = new Object[64];

    static {
        java.util.Arrays.setAll(MINT_LOCKS, i -> new Object());
    }

    private static Object mintLock(String certName) {
        return MINT_LOCKS[Math.floorMod(certName.hashCode(), MINT_LOCKS.length)];
    }

    private final Map<Refusal, WarningWindow> refusalWarnings = new EnumMap<>(Refusal.class);
    private final LongSupplier clock;
    private final Consumer<String> warn;
    private final AtomicInteger onDemandStored;
    private final int maxOnDemandCerts;
    private final int maxServedNames;

    /**
     * Pre-mints the certs for every intercepted domain and its one-level wildcard, so the
     * common names are ready (and persisted) before the first handshake.
     */
    InterceptedCertOptions(CertificateAuthority ca, Set<String> interceptedDomains) throws Exception {
        this(ca, interceptedDomains, MAX_ON_DEMAND_CERTS, MAX_SERVED_NAMES);
    }

    InterceptedCertOptions(CertificateAuthority ca, Set<String> interceptedDomains,
                           int maxOnDemandCerts, int maxServedNames) throws Exception {
        this(ca, new CertStore(ca), interceptedDomains, maxOnDemandCerts, maxServedNames);
    }

    InterceptedCertOptions(CertificateAuthority ca, CertStore store, Set<String> interceptedDomains,
                           int maxOnDemandCerts, int maxServedNames) throws Exception {
        this(ca, store, interceptedDomains, maxOnDemandCerts, maxServedNames, System::nanoTime, ProxyLog::warn);
    }

    /** {@code clock} and {@code warn} let a test see which refusals are logged and when. */
    InterceptedCertOptions(CertificateAuthority ca, CertStore store, Set<String> interceptedDomains,
                           int maxOnDemandCerts, int maxServedNames,
                           LongSupplier clock, Consumer<String> warn) throws Exception {
        this.ca = ca;
        this.clock = clock;
        this.warn = warn;
        for (var refusal : Refusal.values()) refusalWarnings.put(refusal, new WarningWindow());
        this.maxOnDemandCerts = maxOnDemandCerts;
        this.maxServedNames = maxServedNames;
        this.store = store;
        this.domains = interceptedDomains.stream()
                .map(d -> d.toLowerCase(Locale.ROOT))
                .filter(d -> {
                    if (CertStore.isHostname(d)) return true;
                    // Tool YAML domains are not syntax-checked; one bad entry must not
                    // take down interception for every other domain.
                    ProxyLog.warn("Not minting a certificate for intercepted domain '" + d
                            + "': not a valid hostname");
                    return false;
                })
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        var names = domains.stream()
                .sorted()
                .flatMap(d -> java.util.stream.Stream.of(d, "*." + d))
                .toList();
        names.parallelStream().forEach(store::get);
        this.onDemandStored = new AtomicInteger((int) store.storedNames().stream()
                .filter(n -> !isPreMinted(n))
                .count());
        this.defaultFactory = factoryFor(emptyKeyStore());
    }

    /**
     * The certificate name that verifies for {@code serverName}, or {@code null} when the
     * name is not under any intercepted domain (or is not a hostname at all). Pure, so the
     * "every name DNS sends here gets a matching leaf" rule is testable on its own.
     */
    static String certNameFor(String serverName, Set<String> interceptedDomains) {
        if (serverName == null) return null;
        var name = serverName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (!CertStore.isHostname(name)) return null;
        if (interceptedDomains.contains(name)) return name;
        int firstDot = name.indexOf('.');
        if (firstDot < 0) return null;
        for (int dot = firstDot; dot >= 0; dot = name.indexOf('.', dot + 1)) {
            if (interceptedDomains.contains(name.substring(dot + 1))) {
                // One label below d gives "*.d"; deeper names get their own parent's wildcard.
                return "*." + name.substring(firstDot + 1);
            }
        }
        return null;
    }

    /** The key manager for {@code serverName}, or {@code null} to refuse the handshake. */
    private KeyManagerFactory resolve(String serverName) {
        var certName = certNameFor(serverName, domains);
        if (certName == null) {
            // Keyed on the shown name, so the window holds bounded strings and case variants are one name.
            var shown = safeName(serverName);
            warnRefusal(Refusal.OFF_DOMAIN, shown.toLowerCase(Locale.ROOT), "Refusing TLS handshake for '" + shown
                    + "': not under any intercepted domain");
            return null;
        }
        var name = serverName.toLowerCase(Locale.ROOT);
        // Racing callers can overshoot by a few; the bound only has to be finite.
        if (!served.contains(name) && served.size() >= maxServedNames) {
            warnRefusal(Refusal.SERVED_CAP, ONCE_A_WINDOW, "Refusing TLS handshake for '" + safeName(serverName)
                    + "': already serving "
                    + maxServedNames + " distinct names; reload the proxy to reset");
            return null;
        }
        var factory = factories.get(certName);
        if (factory == null) {
            // Not computeIfAbsent: it holds a bin of the map for the whole mint, so a name already
            // minted could wait for another's RSA key generation.
            synchronized (mintLock(certName)) {
                factory = factories.get(certName);
                if (factory == null) {
                    factory = mint(certName);
                    // A null from mint() is not stored, so a name refused at the cap stays refused
                    // and does not consume MAX_SERVED_NAMES quota.
                    if (factory != null) factories.put(certName, factory);
                }
            }
        }
        if (factory != null) {
            served.add(name);
        }
        return factory;
    }

    /** Logs {@code message} once per key and window of its reason (see {@link WarningWindow}). */
    private void warnRefusal(Refusal reason, String key, String message) {
        if (refusalWarnings.get(reason).shouldLog(key, clock.getAsLong())) {
            warn.accept(message);
        }
    }

    private static String safeName(String serverName) {
        var clean = dev.incusspawn.util.OutputFormat.oneLine(serverName);
        return clean.length() <= 128 ? clean : clean.substring(0, 128) + "...";
    }

    private boolean isPreMinted(String certName) {
        return domains.contains(certName)
                || (certName.startsWith("*.") && domains.contains(certName.substring(2)));
    }

    private KeyManagerFactory mint(String certName) {
        boolean counted = false;
        if (!isPreMinted(certName) && !store.isStored(certName)) {
            if (onDemandStored.incrementAndGet() > maxOnDemandCerts) {
                onDemandStored.decrementAndGet();
                warnRefusal(Refusal.ON_DEMAND_CAP, ONCE_A_WINDOW, "Refusing TLS handshake for '" + certName + "': " + maxOnDemandCerts
                        + " on-demand certificates already stored; delete unneeded _wildcard.* files"
                        + " under ~/.config/incus-spawn/certs/ to make room");
                return null;
            }
            counted = true;
            ProxyLog.info("Minting certificate for " + certName);
        }
        try {
            var keyStore = emptyKeyStore();
            addEntry(keyStore, certName, store.get(certName));
            return factoryFor(keyStore);
        } catch (Exception e) {
            if (counted) onDemandStored.decrementAndGet();
            // Never throw out of Netty's SNI mapper: returning null fails the handshake immediately
            // rather than hanging the connection until the handshake timeout.
            ProxyLog.warn("Could not build a key manager for " + certName + ": " + e.getMessage());
            return null;
        }
    }

    private void addEntry(KeyStore keyStore, String alias, CertificateAuthority.CertEntry entry) {
        try {
            keyStore.setKeyEntry(alias, entry.key(), PASSWORD,
                    new X509Certificate[]{entry.cert(), ca.caCert()});
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the certificate for " + alias, e);
        }
    }

    private static KeyStore emptyKeyStore() throws Exception {
        var keyStore = KeyStore.getInstance("JKS");
        keyStore.load(null, null);
        return keyStore;
    }

    private static KeyManagerFactory factoryFor(KeyStore keyStore) throws Exception {
        var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keyStore, PASSWORD);
        return factory;
    }

    // Immutable apart from its caches, which are safe to share: Vert.x copies options when
    // they are set on a server, and each reload builds a fresh instance.
    @Override
    public KeyCertOptions copy() {
        return this;
    }

    @Override
    public KeyManagerFactory getKeyManagerFactory(Vertx vertx) {
        return defaultFactory;
    }

    @Override
    public Function<String, KeyManagerFactory> keyManagerFactoryMapper(Vertx vertx) {
        return this::resolve;
    }
}
