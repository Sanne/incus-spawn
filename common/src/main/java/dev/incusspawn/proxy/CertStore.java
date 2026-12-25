package dev.incusspawn.proxy;

import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.format;

import dev.incusspawn.OwnDirectory;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.DerEncoder;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.proxy.CertificateAuthority.CertEntry;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Domain-keyed persistent cache of MITM leaf certificates.
 * <p>
 * Leaf certs are stored under {@code ~/.config/incus-spawn/certs/} as
 * {@code <domain>.crt} / {@code <domain>.key} (wildcards encoded as
 * {@code _wildcard.<domain>}), signed by the {@link CertificateAuthority}.
 * <p>
 * <b>Why persist instead of minting per proxy start.</b> A leaf cert's
 * {@code notBefore} is stamped from the host clock at the moment it is minted.
 * The macOS proxy runs under launchd with {@code KeepAlive=true}, so it is
 * relaunched (and previously re-minted every cert) whenever it exits — including
 * right after the Mac wakes, when the host clock has already jumped forward to
 * real time but the Incus VM's clock is still lagging. A freshly minted cert
 * then has a {@code notBefore} in the container's future and fails validation
 * with "certificate is not yet valid". Persisting the leaf and reusing it across
 * restarts keeps the original {@code notBefore} (stamped while the clocks were in
 * sync), so the container's lagging-but-monotonic clock always accepts it.
 * <p>
 * A cert is re-minted only when it is missing, signed by a rotated CA, or close
 * to expiry — all rare events for which {@code CertificateAuthority}'s backdate
 * is the safety margin.
 * <p>
 * Certs are keyed by domain, never by container: a leaf is a function of
 * {@code (domain, CA)} and is identical for every container that intercepts that
 * domain. Per-container interception (a future feature) is a routing/DNS concern
 * — it decides which domains reach the proxy for a given container — and does not
 * change cert identity, so this store stays domain-keyed.
 */
public class CertStore {
    private static final Pattern PEM_ARMOR = Pattern.compile("-----[A-Z ]+-----");
    private static final Pattern WHITESPACE_CHAR = Pattern.compile("\\s");

    /** Re-mint a stored cert once it falls within this window of its expiry. */
    private static final long RENEW_BEFORE_EXPIRY_MS = 30L * 24 * 60 * 60 * 1000;

    private final CertificateAuthority ca;
    private final Path dir;
    private final ConcurrentHashMap<String, CertEntry> memory = new ConcurrentHashMap<>();

    /**
     * A lock per leaf file name for every store in this process: a config reload makes a new
     * store while the old one still mints, and one's removal of leftovers must not take the other's
     * copy mid-write. Keyed by {@link #fileName}, so {@code *.foo.com} and a literal
     * {@code _wildcard.foo.com}, which share files, share the lock too. It guards this process's
     * writes only: isx runs one proxy, and a second one on the same {@code certs/} could remove a
     * copy mid-write, which fails that save with a warning while the leaf is served from memory.
     * Striped, so the locks stay a fixed number however many names a long-running proxy mints: two
     * names on one stripe only wait for each other.
     */
    private static final Object[] PERSISTING = new Object[64];

    static {
        java.util.Arrays.setAll(PERSISTING, i -> new Object());
    }

    private static Object persisting(String fileName) {
        return PERSISTING[Math.floorMod(fileName.hashCode(), PERSISTING.length)];
    }

    public CertStore(CertificateAuthority ca) {
        this.ca = ca;
        this.dir = SpawnConfig.configDir().resolve("certs");
    }

    /**
     * Return a leaf cert for {@code domain}, reusing the persisted one when it is
     * still usable, otherwise minting, persisting, and caching a fresh one.
     * Safe to call concurrently; a domain already in memory never waits for another's mint.
     */
    public CertEntry get(String domain) {
        // Names can come from a container's SNI and become file names below: accept only a
        // hostname, optionally as a one-label wildcard, so nothing can steer the path.
        var host = domain.startsWith("*.") ? domain.substring(2) : domain;
        if (!isHostname(host)) {
            throw new IllegalArgumentException("Not a hostname: " + domain);
        }
        var cached = memory.get(domain);
        if (cached != null) return cached;
        // Not computeIfAbsent: it holds a bin of the map, and every name in it, for the whole mint.
        synchronized (persisting(fileName(domain))) {
            cached = memory.get(domain);
            if (cached != null) return cached;
            var entry = loadOrMint(domain);
            memory.put(domain, entry);
            return entry;
        }
    }

    /** Whether a cert for {@code name} is on disk, usable or not. */
    public boolean isStored(String name) {
        return Files.exists(certPath(name));
    }

    /**
     * The names of every cert on disk, wildcards as {@code *.<domain>}. Lets a caller bound
     * what accumulates here across proxy runs, since nothing is ever deleted.
     */
    public java.util.Set<String> storedNames() {
        if (!Files.isDirectory(dir)) return java.util.Set.of();
        try (var files = Files.list(dir)) {
            return files.map(f -> f.getFileName().toString())
                    .filter(n -> n.endsWith(".crt"))
                    .map(n -> n.substring(0, n.length() - ".crt".length()))
                    .map(n -> n.startsWith("_wildcard.") ? "*." + n.substring("_wildcard.".length()) : n)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        } catch (java.io.IOException e) {
            return java.util.Set.of();
        }
    }

    /**
     * Whether {@code name} is a lower-case DNS hostname of at least two labels: LDH labels
     * (plus {@code _}, which real hosts use) of at most 63 characters, 253 in all.
     */
    public static boolean isHostname(String name) {
        if (name == null) return false;
        int len = name.length();
        if (len == 0 || len > 253) return false;
        int labels = 0;
        int labelLen = 0;
        char last = 0;
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c == '.') {
                if (labelLen == 0 || last == '-') return false;
                labels++;
                labelLen = 0;
            } else {
                boolean alnumOrUnderscore = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
                if (!alnumOrUnderscore && (c != '-' || labelLen == 0)) return false;
                labelLen++;
                if (labelLen > 63) return false;
                last = c;
            }
        }
        if (labelLen == 0 || last == '-') return false;
        return labels >= 1;
    }

    /** Called with the file name's lock held. Package-private so that a test can block one name's mint. */
    CertEntry loadOrMint(String domain) {
        var existing = tryLoad(domain);
        if (existing != null && isUsable(existing)) {
            return existing;
        }
        var fresh = ca.generateDomainCert(domain);
        persist(domain, fresh);
        return fresh;
    }

    private boolean isUsable(CertEntry entry) {
        var cert = entry.cert();
        // Re-mint if the key is not the cert's: the two are separate renames, so a crash or a
        // failed key write between them leaves a new cert beside the old key, and every
        // handshake for the domain would fail until the cert nears expiry.
        if (!(entry.key() instanceof java.security.interfaces.RSAKey key)
                || !(cert.getPublicKey() instanceof java.security.interfaces.RSAKey pub)
                || !key.getModulus().equals(pub.getModulus())) return false;
        // Re-mint if the cert lacks AKI or SKI (pre-fix certs without RFC 5280 extensions).
        // Checked before the signature verify: a map lookup rules out the whole upgrade
        // cohort without paying for an RSA verify per cert.
        if (cert.getExtensionValue(DerEncoder.AKI_OID) == null
                || cert.getExtensionValue(DerEncoder.SKI_OID) == null) return false;
        try {
            // Re-mint if the stored cert was signed by a different (rotated) CA.
            cert.verify(ca.caCert().getPublicKey());
        } catch (Exception e) {
            return false;
        }
        // Re-mint if expired or close to expiry.
        return cert.getNotAfter().after(new Date(System.currentTimeMillis() + RENEW_BEFORE_EXPIRY_MS));
    }

    private CertEntry tryLoad(String domain) {
        var certFile = certPath(domain);
        var keyFile = keyPath(domain);
        if (!Files.exists(certFile, LinkOption.NOFOLLOW_LINKS) || !Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            var uid = HostRouteSecret.ownUid(dir.getParent());
            OwnDirectory.require(dir, uid, uid, "the proxy");
            OwnDirectory.requireOwnFile(certFile, uid, "the proxy");
            var cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(Files.readAllBytes(certFile)));
            var keyPem = new String(OwnDirectory.readOwnerOnly(keyFile, uid, CertificateAuthority.MAX_KEY_BYTES, "the proxy"),
                    StandardCharsets.UTF_8);
            var key = loadPrivateKey(keyPem);
            return new CertEntry(key, cert);
        } catch (Exception e) {
            // Corrupt, unreadable, or non-owner-only on-disk cert/key: treat as absent and re-mint.
            return null;
        }
    }

    private void persist(String domain, CertEntry entry) {
        try {
            OwnDirectory.create(dir.getParent());
            OwnDirectory.createPrivate(dir);
            var uid = HostRouteSecret.ownUid(dir.getParent());
            // Its file names list the intercepted domains: narrow one an older isx left open, before
            // the check, which would otherwise refuse a group-writable one for good. Only our own,
            // and never through a link, which the check then refuses.
            if (OwnDirectory.isPosix(dir) && !Files.isSymbolicLink(dir)
                    && (uid == null || OwnDirectory.uidOf(dir) == uid)) {
                Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            }
            OwnDirectory.require(dir, uid, uid, "the proxy");
            var certFile = certPath(domain);
            var keyFile = keyPath(domain);
            if (Files.isSymbolicLink(certFile) || Files.isSymbolicLink(keyFile)) {
                throw new IOException("refusing to overwrite a symlink in " + dir);
            }
            var certPem = DerEncoder.toPem("CERTIFICATE", entry.cert().getEncoded());
            var keyPem = DerEncoder.toPem("PRIVATE KEY", entry.key().getEncoded());
            // A crash's leftover copies hold a private key: gone before the write, best effort.
            // get() holds the file name's lock, so no write of this process is under way.
            for (var file : List.of(certFile, keyFile)) {
                try {
                    HostFile.removeLeftovers(file);
                } catch (IOException leftover) {
                    // tried again at the next mint
                }
            }
            // Unsynced: this runs inside a handshake, and a leaf lost to a power loss is minted again.
            HostFile.at(certFile).remadeWhenLost().notFollowingLinks().ownerOnly().replace(certPem);
            HostFile.at(keyFile).remadeWhenLost().notFollowingLinks().ownerOnly().replace(keyPem);
        } catch (Exception e) {
            // Best-effort: an in-memory cert still serves this run; it just won't
            // have a stable notBefore across restarts until persistence succeeds.
            // A HostFile.Failure already names the file and what fixes it
            BuildOutput.warn(e instanceof HostFile.Failure ? lines(e.getMessage())
                            : format("Could not save the proxy's certificate for %s: %s", line(domain), line(e.getMessage())),
                    "The proxy serves it from memory, and makes a new one after a restart.");
        }
    }

    private Path certPath(String domain) { return dir.resolve(fileName(domain) + ".crt"); }
    private Path keyPath(String domain)  { return dir.resolve(fileName(domain) + ".key"); }

    /** Encode a domain into a filesystem-safe stem ({@code *.foo} → {@code _wildcard.foo}). */
    static String fileName(String domain) {
        return domain.startsWith("*.") ? "_wildcard." + domain.substring(2) : domain;
    }

    private static PrivateKey loadPrivateKey(String pem) throws Exception {
        var base64 = WHITESPACE_CHAR.matcher(PEM_ARMOR.matcher(pem).replaceAll("")).replaceAll("");
        var der = Base64.getDecoder().decode(base64);
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
    }
}
