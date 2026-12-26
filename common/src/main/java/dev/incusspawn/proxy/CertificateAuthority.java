package dev.incusspawn.proxy;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.util.BuildOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.ClientLog;
import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.Platform;
import dev.incusspawn.Warnings;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.MacKeychainTrust;
import dev.incusspawn.util.SystemTrust;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.incusspawn.DerEncoder.*;

/**
 * Manages a self-signed CA for the MITM TLS proxy.
 * <p>
 * The CA key and certificate are stored at {@code ~/.config/incus-spawn/ca.key}
 * and {@code ~/.config/incus-spawn/ca.crt} with owner-only permissions.
 * <p>
 * Per-domain certificates are generated on-the-fly using pure Java DER encoding,
 * signed by this CA, and cached on disk by {@link CertStore} across proxy restarts.
 */
public class CertificateAuthority {
    private static final Pattern PEM_ARMOR = Pattern.compile("-----[A-Z ]+-----");
    private static final Pattern WHITESPACE_CHAR = Pattern.compile("\\s");

    /**
     * How far back {@code notBefore} is set on generated certs, to tolerate clock
     * skew between the host that mints a cert and a (possibly lagging) container
     * that validates it. Leaf certs are persisted and reused across proxy restarts
     * (see {@link CertStore}), so this margin only matters at the rare moments a
     * cert is freshly minted: first install, CA rotation, and near-expiry renewal.
     */
    private static final long BACKDATE_MS = 2L * 24 * 60 * 60 * 1000;

    private static Path caKeyFile() { return SpawnConfig.configDir().resolve("ca.key"); }
    private static Path caCertFile() { return SpawnConfig.configDir().resolve("ca.crt"); }

    /**
     * The CA certificate that {@link #reissueWithSki} replaced, kept so that images
     * built against it can be recognised as carrying a superseded — not a rotated — CA.
     */
    private static Path caSupersededCertFile() {
        return SpawnConfig.configDir().resolve("ca-superseded.crt");
    }

    /** Set once the SKI upgrade has failed, so it is attempted at most once per process. */
    private static volatile boolean reissueFailed;

    private final PrivateKey caKey;
    private final X509Certificate caCert;

    private CertificateAuthority(PrivateKey caKey, X509Certificate caCert) {
        this.caKey = caKey;
        this.caCert = caCert;
    }

    /**
     * Load existing CA from disk, or generate a new one if none exists.
     * <p>
     * Every instance trusts the CA, so it is made again only on proof that nothing is at its
     * key's name ({@link HostFile#isAbsent}), never because {@link Files#exists} said false, which
     * it also says for a file it cannot look at. A certificate missing beside its key is issued
     * again over that key, so leaves signed with it still verify. A key or certificate isx cannot
     * read is an error naming what fixes it, and is kept.
     */
    public static CertificateAuthority loadOrCreate() {
        try {
            if (!HostFile.isAbsent(caKeyFile()) && !HostFile.isAbsent(caCertFile())) {
                try {
                    return load();
                } catch (StaleCertificate stale) {
                    // replaced below, under the lock
                } catch (HostFile.Failure gone) {
                    // The certificate removed since the look, as another isx replacing a stale one does, or the
                    // key, as a person does: each is made below, under the lock, as when it was absent at the look
                    if (!(gone.getCause() instanceof java.nio.file.NoSuchFileException)) throw gone;
                }
            }
            // Made under a lock, the CLI's and the proxy's alike: a second maker would delete the
            // certificate the first just made, and the two would then serve different ones
            try (var ignored = lockMaking()) {
                if (HostFile.isAbsent(caKeyFile())) return generate();
                if (HostFile.isAbsent(caCertFile())) return certify();
                return loadReplacingStale(CertificateAuthority::certify);
            }
        } catch (HostFile.Failure | DamagedKey | DamagedCertificate e) {
            throw new RuntimeException(e.getMessage(), e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to load or create CA: " + e.getMessage(), e);
        }
    }

    /**
     * Check whether a CA certificate already exists on disk. False also when it cannot be looked
     * at: only {@link #loadOrCreate()}, which tells the two apart, may make one.
     */
    public static boolean exists() {
        return Files.exists(caKeyFile()) && Files.exists(caCertFile());
    }

    /**
     * Generate a TLS certificate for the given domain, signed by this CA.
     * The certificate includes the domain as both CN and a SAN DNS entry.
     * Uses pure Java DER encoding — no openssl processes, no JDK internal APIs.
     */
    public CertEntry generateDomainCert(String domain) {
        try {
            var keyGen = KeyPairGenerator.getInstance("RSA");
            keyGen.initialize(2048);
            var keyPair = keyGen.generateKeyPair();

            var notBefore = new Date(System.currentTimeMillis() - BACKDATE_MS);
            var expiry = new Date(notBefore.getTime() + 366L * 24 * 60 * 60 * 1000);
            var serial = new BigInteger(128, new SecureRandom());

            var algId = sha256WithRsaAid();
            var tbsCert = derSequence(concat(
                    derExplicit(0, derInteger(BigInteger.valueOf(2))),   // v3
                    derInteger(serial),
                    algId,
                    caCert.getSubjectX500Principal().getEncoded(),      // issuer
                    derSequence(concat(derUtcTime(notBefore), derUtcTime(expiry))),
                    derDistinguishedName(domain),                       // subject
                    keyPair.getPublic().getEncoded(),                   // SubjectPublicKeyInfo
                    derExplicit(3, derSequence(concat(                  // extensions
                            derExtension(oidBasicConstraints(), true,
                                    derSequence(new byte[]{0x01, 0x01, 0x00})),
                            derExtension(oidSubjectAltName(), false,
                                    derSequence(derDnsName(domain))),
                            derExtension(oidSubjectKeyIdentifier(), false,
                                    derOctetString(computeKeyIdentifier(keyPair.getPublic()))),
                            derExtension(oidAuthorityKeyIdentifier(), false,
                                    derAuthorityKeyIdentifier(computeKeyIdentifier(caCert.getPublicKey())))
                    )))
            ));

            var cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(signAndWrap(tbsCert, caKey)));
            return new CertEntry(keyPair.getPrivate(), cert);
        } catch (Exception e) {
            throw new RuntimeException("Failed to generate cert for " + domain + ": " + e.getMessage(), e);
        }
    }

    /**
     * Return the CA certificate in PEM format, suitable for installing
     * in a container's trust store. Encoded from the certificate this instance holds, never
     * read from disk, so it always agrees with {@link #caFingerprint()}.
     */
    public String caCertPem() {
        try {
            return toPem("CERTIFICATE", caCert.getEncoded());
        } catch (CertificateEncodingException e) {
            throw new RuntimeException("Failed to encode CA cert: " + e.getMessage(), e);
        }
    }

    public String caFingerprint() {
        try {
            return fingerprintOf(caCert);
        } catch (Exception e) {
            throw new RuntimeException("Failed to compute CA fingerprint", e);
        }
    }

    /**
     * Fingerprint of the existing CA on disk, or empty when none exists.
     * Loads the CA through {@link #loadOrCreate()}, which performs the one-time SKI upgrade on a
     * pre-SKI certificate if needed.
     */
    public static String currentCaFingerprint() {
        if (!exists()) return "";
        return loadOrCreate().caFingerprint();
    }

    /**
     * The p11-kit trust paths of the distros that use them, read wherever they exist: Fedora and
     * RHEL's, Arch's, then SUSE's, each the administrator's before the packages'. Each is the
     * {@code trust-paths} its distro builds p11-kit with. Only their {@code anchors/} and
     * blocklist directories are read, never a bundle of public roots beside them, such as Fedora's
     * Mozilla bundle at the top of {@code /usr/share/pki/ca-trust-source/}. None on macOS, where
     * the Keychain's admin domain is the one source: a Mac's {@code /usr/local} can belong to the
     * user (Homebrew), and a CA a user-level process could add must not reach instances.
     * Tests point it elsewhere.
     */
    static List<Path> hostTrustPaths = Platform.isMacOS() ? List.of() : List.of(
            Path.of("/etc/pki/ca-trust/source"), Path.of("/usr/share/pki/ca-trust-source"),
            Path.of("/etc/ca-certificates/trust-source"), Path.of("/usr/share/ca-certificates/trust-source"),
            Path.of("/etc/pki/trust"), Path.of("/usr/share/pki/trust"));
    /**
     * Debian's and Ubuntu's directory for a local CA, which {@code update-ca-certificates} reads
     * with its subdirectories, {@code *.crt} alone. Debian has no blocklist directory. None
     * ({@code null}) on macOS, as {@link #hostTrustPaths}. Tests point it elsewhere.
     */
    static Path hostDebianLocalCaDir = Platform.isMacOS() ? null : Path.of("/usr/local/share/ca-certificates");
    /**
     * The blocklist directories beside each trust path's {@code anchors/}: {@code blocklist/} since
     * p11-kit 0.24, {@code blacklist/} before it (SUSE Leap's p11-kit still reads only that one).
     * Both are read on every host: a {@code blacklist/} a newer p11-kit no longer reads can only
     * take trust away in an instance, never add it.
     */
    private static final List<String> BLOCKLIST_DIRS = List.of("blocklist", "blacklist");
    /** What {@code host-ca.propagate} reads from the macOS Keychain; none elsewhere. Tests replace it. */
    static Supplier<MacKeychainTrust.Trust> hostKeychain = SystemTrust::keychain;
    private static final String GUEST_ANCHORS_DIR = "/etc/pki/ca-trust/source/anchors/";
    private static final String GUEST_BLOCKLIST_DIR = "/etc/pki/ca-trust/source/blocklist/";

    /**
     * The trust anchors an instance should hold: the MITM proxy CA, plus host CA anchors when
     * {@code host-ca.propagate} is enabled: the host's anchor files and, on macOS, what an
     * administrator trusts for SSL in the Keychain, less what the Keychain denies (#1530). {@code files} is keyed by {@code isx-<sha256>.crt}
     * (the SHA-256 of the X.509 DER), with PEM content as the value. Content-addressable naming
     * eliminates filename collisions and shell-injection via filenames.
     * {@code blocklist} holds, named and encoded the same way, the certificates the host's p11-kit
     * blocklists, which the instance's {@code update-ca-trust} then distrusts too (#2788).
     */
    public record TrustAnchors(String caFingerprint, SortedMap<String, String> files, SortedMap<String, String> blocklist) {

        /**
         * What an instance holding this set is stamped with: the CA's fingerprint, then
         * {@code +} and a fingerprint over the host anchors and blocklist when there are any. The CA's part
         * stays readable on its own, so a stamp still says which CA an image was built against
         * after the host anchors change ({@link CaTrust}); without host anchors or blocklist it is the CA's
         * fingerprint alone, as every image was stamped before host anchors existed. With no
         * blocklist it is what it was before the blocklist was read, so a host with anchors alone
         * reconciles nothing on upgrade.
         */
        public String stamp() {
            var hostFiles = new TreeMap<>(files);
            hostFiles.remove(anchorFile(caFingerprint));
            // A blocklist entry's name cannot be an anchor's: an anchor's has no slash
            blocklist.forEach((name, pem) -> hostFiles.put("blocklist/" + name, pem));
            return hostFiles.isEmpty() ? caFingerprint : caFingerprint + "+" + digest(hostFiles);
        }
    }

    /**
     * The trust set for this host. Creates the CA if there is none yet: every caller is about
     * to install the set into an instance, and an instance must trust the CA its proxy signs with.
     * A host anchor file that cannot be read as certificates goes to {@link Warnings}, once per
     * channel: the set is read again on every use, and the same file would be reported each time.
     */
    public static TrustAnchors collectTrustAnchors() {
        return collectTrustAnchors(SpawnConfig.load());
    }

    /** {@link #collectTrustAnchors()} under a config.yaml the caller already read. */
    public static TrustAnchors collectTrustAnchors(SpawnConfig config) {
        var ca = loadOrCreate();
        var caFingerprint = ca.caFingerprint();
        var files = new TreeMap<String, String>();
        files.put(anchorFile(caFingerprint), ca.caCertPem().strip());
        var blocklist = new TreeMap<String, String>();
        if (config.hostCa().propagate()) {
            HOST_SCANS.incrementAndGet();
            var caKey = publicKeyOf(ca.caCert());
            var blockedKeys = new HashSet<String>();
            for (var cert : hostBlocklist()) {
                var key = publicKeyOf(cert);
                blockedKeys.add(key);
                // By key, as p11-kit matches: a certificate over the CA's key, such as the one it
                // superseded, would distrust it too, and the CA would fail every request its proxy intercepts
                if (key.equals(caKey)) {
                    Warnings.warn("host-ca: the host blocklists the isx CA's key, which instances keep trusting:"
                            + " their proxy cannot work without it");
                    continue;
                }
                addAnchor(blocklist, cert, "CERTIFICATE", new byte[0]);
            }
            addHostAnchors(files, hostKeychain.get(), blockedKeys);
        }
        return new TrustAnchors(caFingerprint, files, blocklist);
    }

    private static String anchorFile(String fingerprint) {
        return "isx-" + fingerprint + ".crt";
    }

    /**
     * Adds the certificates in the host's anchor files, each keyed by its own fingerprint and
     * re-encoded as PEM from its DER: nothing else in a file (a private key, comments, bag
     * attributes, its line endings) reaches a guest or the stamp. A file that does not parse as
     * certificates throws, so it is refused whole. A host copy of the local CA lands on the CA's
     * own entry and is skipped.
     * <p>
     * Then the {@code keychain}'s admin-trusted certificates, the same that isx itself trusts on
     * macOS ({@link SystemTrust}): a TLS-inspection CA is there, not in an anchors directory.
     * The Keychain trusts them for SSL alone, so they are written as an OpenSSL
     * {@code TRUSTED CERTIFICATE} for TLS server and client authentication, which keeps them out of
     * the guest's email and code-signing bundles; a plain certificate in the anchors directory is
     * trusted for every purpose.
     * Whatever the Keychain denies is left out, from either source, as isx leaves it out of its
     * own trust. A Keychain not fully read adds nothing and is reported: guests lose its CAs until
     * a later use reads it, narrower rather than a set nobody could check.
     * A certificate over a key the host blocklists ({@code blockedKeys}, {@link #publicKeyOf}) is left out too,
     * from either source, as the host's p11-kit distrusts it.
     */
    private static void addHostAnchors(SortedMap<String, String> anchors, MacKeychainTrust.Trust keychain,
                                       Set<String> blockedKeys) {
        Predicate<X509Certificate> denied = cert -> keychain.denies(cert) || blockedKeys.contains(publicKeyOf(cert));
        for (var cert : hostAnchorFiles()) {
            if (!denied.test(cert)) addAnchor(anchors, cert, "CERTIFICATE", new byte[0]);
        }
        if (keychain.problem() != null) {
            // Without the problem, which ClientLog has: one message however a read fails, as the TUI re-collects
            Warnings.warn("host-ca: the Keychain could not be fully read, so its CAs are left out of instances"
                    + " (`isx doctor` says why)");
            return;
        }
        for (var cert : keychain.trusted()) {
            if (!denied.test(cert)) addAnchor(anchors, cert, "TRUSTED CERTIFICATE", TLS_TRUST);
        }
    }

    /**
     * OpenSSL's auxiliary trust ({@code X509_CERT_AUX}) that follows a {@code TRUSTED CERTIFICATE}'s
     * DER: trusted for serverAuth and clientAuth, as {@code openssl x509 -addtrust serverAuth
     * -addtrust clientAuth -trustout} writes it, and nothing else. p11-kit reads it from the anchors
     * directory and extracts such a CA into the TLS bundle alone.
     */
    private static final byte[] TLS_TRUST = derSequence(derSequence(concat(
            new byte[] {0x06, 0x08, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01},     // id-kp-serverAuth
            new byte[] {0x06, 0x08, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02})));  // id-kp-clientAuth

    /** Keyed by the certificate's own fingerprint, whatever trust follows it; the first source to name it wins. */
    private static void addAnchor(SortedMap<String, String> anchors, X509Certificate cert, String label, byte[] trust) {
        try {
            anchors.putIfAbsent(anchorFile(fingerprintOf(cert)), toPem(label, concat(cert.getEncoded(), trust)).strip());
        } catch (Exception e) {
            Warnings.warn(format("host-ca: skipped %s, which cannot be encoded: %s",
                    line(cert.getSubjectX500Principal()), line(e.getMessage())));
        }
    }

    /**
     * The certificates of the host's anchor files, in {@link #hostTrustPaths} order and then Debian's:
     * the {@code .crt} and {@code .pem} files directly in each trust path's {@code anchors/}, and the
     * {@code .crt} files anywhere under {@link #hostDebianLocalCaDir}, as {@code update-ca-certificates}
     * reads it. A file that does not parse is skipped.
     */
    private static List<X509Certificate> hostAnchorFiles() {
        var certs = new ArrayList<X509Certificate>();
        for (var trustPath : hostTrustPaths) {
            for (var file : listFiles(trustPath.resolve("anchors"), false)) {
                var name = file.getFileName().toString();
                if (name.endsWith(".crt") || name.endsWith(".pem")) readCertificates(file, certs);
            }
        }
        for (var file : hostDebianLocalCaDir == null ? List.<Path>of() : listFiles(hostDebianLocalCaDir, true)) {
            if (file.getFileName().toString().endsWith(".crt")) readCertificates(file, certs);
        }
        return certs;
    }

    /**
     * The certificates the host's p11-kit blocklists: every file in each trust path's blocklist
     * directories, whatever its name, as p11-kit reads them ({@link #blocklistCertificates}). What
     * a file holds that is not a certificate is reported and not carried: an instance then trusts
     * what it names, as before.
     */
    private static List<X509Certificate> hostBlocklist() {
        var certs = new ArrayList<X509Certificate>();
        for (var trustPath : hostTrustPaths) {
            for (var dir : BLOCKLIST_DIRS) {
                for (var file : listFiles(trustPath.resolve(dir), false)) {
                    String notCarried;
                    try {
                        var read = blocklistCertificates(Files.readAllBytes(file));
                        certs.addAll(read.certs());
                        notCarried = read.notCarried();
                    } catch (Exception e) {
                        notCarried = e.getMessage();
                    }
                    if (notCarried != null) {
                        Warnings.warn(format("host-ca: did not carry all of the blocklist file %s into instances,"
                                + " which still trust what the rest names: only X.509 certificates are carried: %s",
                                line(file), line(notCarried)));
                    }
                }
            }
        }
        return certs;
    }

    /** A PEM block a blocklist file may hold a certificate in: plain, or OpenSSL's trusted form. */
    private static final Pattern BLOCKLIST_PEM = Pattern.compile(
            "-----BEGIN (TRUSTED )?CERTIFICATE-----([A-Za-z0-9+/=\\s]*)-----END (?:TRUSTED )?CERTIFICATE-----");
    private static final Pattern PEM_BEGIN = Pattern.compile("-----BEGIN ");

    /** What a blocklist file gave: its certificates, and what else it held when it held more ({@code null} when not). */
    record BlocklistRead(List<X509Certificate> certs, String notCarried) {}

    /**
     * The certificates in a blocklist file: DER, or every {@code CERTIFICATE} and OpenSSL
     * {@code TRUSTED CERTIFICATE} PEM block, which p11-kit reads there too. A trusted block's
     * certificate is its DER's leading SEQUENCE; the trust settings after it do not matter to a
     * distrust. Unlike an anchor file, a file that also holds something else still gives its
     * certificates, since leaving them out would only keep trusted what the host distrusts.
     *
     * @throws Exception when the file is neither DER nor holds a block that parses
     */
    static BlocklistRead blocklistCertificates(byte[] content) throws Exception {
        var text = new String(content, StandardCharsets.ISO_8859_1);
        if (!text.contains("-----BEGIN ")) {
            return new BlocklistRead(SystemTrust.certificates(new ByteArrayInputStream(content)), null);
        }
        var factory = CertificateFactory.getInstance("X.509");
        var certs = new ArrayList<X509Certificate>();
        var problems = new ArrayList<String>();
        var matcher = BLOCKLIST_PEM.matcher(text);
        while (matcher.find()) {
            try {
                var der = Base64.getMimeDecoder().decode(matcher.group(2));
                if (matcher.group(1) != null) der = leadingSequence(der);
                certs.add((X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der)));
            } catch (Exception e) {
                problems.add(e.getMessage());
            }
        }
        var others = PEM_BEGIN.matcher(text).results().count() - certs.size() - problems.size();
        if (others > 0) problems.add(others + " PEM block(s) that are not certificates");
        return new BlocklistRead(certs, problems.isEmpty() ? null : String.join("; ", problems));
    }

    /** The DER of the SEQUENCE that {@code der} starts with: what follows it is dropped. */
    private static byte[] leadingSequence(byte[] der) throws CertificateException {
        if (der.length < 2 || der[0] != 0x30) throw new CertificateException("not a DER SEQUENCE");
        int length = der[1] & 0xff;
        int header = 2;
        if (length >= 0x80) {
            int octets = length & 0x7f;
            if (octets < 1 || octets > 3 || der.length < 2 + octets) throw new CertificateException("bad DER length");
            length = 0;
            for (int i = 0; i < octets; i++) length = (length << 8) | (der[2 + i] & 0xff);
            header += octets;
        }
        if (header + length > der.length) throw new CertificateException("truncated DER");
        return Arrays.copyOf(der, header + length);
    }

    /** The regular files in {@code dir}, links followed, sorted; with {@code recursive}, in its subdirectories too. None when it does not exist. */
    private static List<Path> listFiles(Path dir, boolean recursive) {
        if (!Files.isDirectory(dir)) return List.of();
        var files = new ArrayList<Path>();
        try {
            Files.walkFileTree(dir, EnumSet.of(FileVisitOption.FOLLOW_LINKS), recursive ? Integer.MAX_VALUE : 1,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (attrs.isRegularFile()) files.add(file);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException e) {
                            // A link loop or an unreadable entry: the rest of the directory still counts
                            Warnings.warn(format("host-ca: cannot read %s: %s", line(file), line(e.getMessage())));
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            Warnings.warn(format("host-ca: cannot list %s: %s", line(dir), line(e.getMessage())));
        }
        files.sort(null);
        return files;
    }

    private static final String ANCHOR_REFUSED = "skipped %s, which must hold only X.509 certificates"
            + " (a private key or anything else in it refuses the whole file)";

    /** Adds the certificates in {@code file}; one that does not parse adds none and warns {@link #ANCHOR_REFUSED}. */
    private static void readCertificates(Path file, List<X509Certificate> certs) {
        try (var in = Files.newInputStream(file)) {
            certs.addAll(SystemTrust.certificates(in));
        } catch (Exception e) {
            Warnings.warn(format("host-ca: " + ANCHOR_REFUSED + ": %s", line(file), line(e.getMessage())));
        }
    }

    /**
     * What p11-kit matches a blocklist entry on: the certificate's public key, so an entry distrusts
     * every certificate over its key, not only itself (checked on Fedora 45's p11-kit 0.26).
     */
    private static String publicKeyOf(X509Certificate cert) {
        return HexFormat.of().formatHex(cert.getPublicKey().getEncoded());
    }

    /** A fingerprint over a set of anchors: changes when any is added, removed or modified. */
    private static String digest(SortedMap<String, String> anchors) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var entry : anchors.entrySet()) {
                digest.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update(entry.getValue().getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Matches exactly the names {@link #anchorFile} writes: {@code isx-}, 64 lowercase hex digits
     * (spelled out rather than a range, which a locale's collation can widen), {@code .crt}.
     * Anything else in the guest's anchors or blocklist directory, such as {@code isx-company.crt}, is not
     * isx's to remove. A {@code case} pattern, never a path: matching nothing, a glob reaches
     * {@code rm} as itself, longer than a file name may be, and fails the script.
     */
    private static final String MANAGED_ANCHOR_PATTERN = anchorFile("[0123456789abcdef]".repeat(64));

    /**
     * Build a shell script that removes all isx-managed anchors (both the old
     * {@code incus-spawn-mitm.crt} and the current {@code isx-<sha256>.crt}) and blocklist
     * entries ({@code isx-<sha256>.crt} in the blocklist directory), writes
     * the given trust set, and runs {@code update-ca-trust}. Uses
     * {@link Container#heredoc} so content cannot escape the heredoc.
     */
    static String buildReconcileScript(SortedMap<String, String> anchors, SortedMap<String, String> blocklist) {
        // set -e: the exit status is the first failure's, so a write that fails is not stamped
        // as done because update-ca-trust, last, succeeded
        var sb = new StringBuilder("set -e\n");
        sb.append("rm -f ").append(GUEST_ANCHORS_DIR).append("incus-spawn-mitm.crt\n");
        for (var dir : List.of(GUEST_ANCHORS_DIR, GUEST_BLOCKLIST_DIR)) {
            sb.append("for f in ").append(dir).append(anchorFile("*")).append("; do\n")
                    .append("  case \"${f##*/}\" in ").append(MANAGED_ANCHOR_PATTERN).append(") rm -f \"$f\" ;; esac\n")
                    .append("done\n");
        }
        writeAll(sb, GUEST_ANCHORS_DIR, anchors);
        if (!blocklist.isEmpty()) {
            sb.append("mkdir -p ").append(GUEST_BLOCKLIST_DIR).append('\n');
            writeAll(sb, GUEST_BLOCKLIST_DIR, blocklist);
        }
        sb.append("update-ca-trust");
        return sb.toString();
    }

    private static void writeAll(StringBuilder sb, String dir, SortedMap<String, String> files) {
        for (var entry : files.entrySet()) {
            sb.append(Container.heredoc("cat > " + dir + entry.getKey(), entry.getValue().strip()));
            sb.append('\n');
        }
    }

    /**
     * Replaces the isx-managed anchors and blocklist entries in {@code container} with {@code trust}, in one exec.
     * A build's own: with no time limit, as every build command has.
     */
    public static IncusClient.ExecResult installTrustAnchors(IncusClient incus, String container, TrustAnchors trust) {
        return GuestExec.in(incus, container).unbounded(GuestExec.BUILD_STEP)
                .root("sh", "-c", buildReconcileScript(trust.files(), trust.blocklist())).captureEnds().orThrow();
    }

    /**
     * How long the reconcile of a running instance's trusted CAs may run: a few file writes and
     * one {@code update-ca-trust}, given ample room on a loaded VM, so only a guest that blocks
     * what isx runs reaches it (design/proxy.md "Host CA propagation").
     */
    static final java.time.Duration RECONCILE_LIMIT = java.time.Duration.ofSeconds(60);

    /** What the reconcile keeps of the guest's output: {@code update-ca-trust}'s warnings at most. */
    static final int RECONCILE_OUTPUT_BYTES = 1024 * 1024;

    /** How an image's stored CA fingerprint relates to the CA on this host. */
    public enum CaStatus {
        /** Built against the current CA cert. */
        CURRENT,
        /** Built against a cert this host re-issued over the same key: stale, but repairable. */
        REPAIRABLE,
        /** Built against a CA this host has no record of — a different key, or another machine. */
        FOREIGN,
        /** No fingerprint stored, or no CA on this host, so nothing can be concluded. */
        UNKNOWN
    }

    /**
     * The fingerprints an image can be compared against, read once so callers that
     * classify many images do not re-read and re-hash the CA per image.
     * <p>
     * Only a stamp's CA part ({@link TrustAnchors#stamp}) is compared: it says which CA an image
     * was built against. Host anchors that changed since are reconciled on first use, as
     * a superseded CA is, and do not make an image foreign.
     */
    public record CaTrust(String current, String superseded, TrustAnchors anchors) {

        /** Fingerprints alone, without the set: what classifying images needs. */
        public CaTrust(String current, String superseded) {
            this(current, superseded, null);
        }

        public static CaTrust snapshot() {
            return new CaTrust(currentCaFingerprint(), supersededCaFingerprint());
        }

        /**
         * {@link #snapshot()} together with the whole set under {@code config}, from one load of the
         * CA, so a branch compares its instance's stamp with what its preflight read (#3382). No set
         * while this host has no CA: only {@link #fixContainerCaIfNeeded} may make one, after the start.
         */
        public static CaTrust withAnchors(SpawnConfig config) {
            if (!exists()) return new CaTrust("", supersededCaFingerprint());
            var anchors = collectTrustAnchors(config);
            return new CaTrust(anchors.caFingerprint(), supersededCaFingerprint(), anchors);
        }

        public CaStatus classify(String storedFingerprint) {
            if (storedFingerprint == null || storedFingerprint.isEmpty() || current.isEmpty()) {
                return CaStatus.UNKNOWN;
            }
            var plus = storedFingerprint.indexOf('+');
            var ca = plus < 0 ? storedFingerprint : storedFingerprint.substring(0, plus);
            if (ca.equals(current)) return CaStatus.CURRENT;
            if (ca.equals(superseded)) return CaStatus.REPAIRABLE;
            return CaStatus.FOREIGN;
        }
    }

    /**
     * Fingerprint of the CA certificate replaced by {@link #reissueWithSki}, or {@code ""}
     * if this CA was never re-issued.
     * <p>
     * Single-slot on purpose: it bridges images built before key identifiers existed, and a
     * second key-preserving re-issue would overwrite it. That is acceptable only because
     * there is exactly one such upgrade; a recurring need would call for stamping the CA's
     * key identifier onto images instead of comparing certificate fingerprints.
     */
    static String supersededCaFingerprint() {
        try {
            if (!Files.exists(caSupersededCertFile())) return "";
            return fingerprintOf(loadCertificate(caSupersededCertFile()));
        } catch (Exception e) {
            return "";
        }
    }

    /** SHA-256 of the certificate's encoding, lower-case hex: what names an {@code isx-<fp>.crt} anchor. */
    public static String fingerprintOf(X509Certificate cert) {
        try {
            return java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Reconcile a container's trust anchors (MITM CA + host CAs) against the current
     * trust set. If mismatched: marks the stamp pending, removes all isx-managed anchors,
     * writes the current set via heredoc, and re-stamps on success. The stamp is
     * marked before cleanup so a failed install retries next time.
     * <p>
     * Serialized per instance across isx processes on this host ({@link #lockTrust}): two
     * reconciles that overlap, each from its own snapshot of the set, would both clean before
     * either writes, so a CA one snapshot had and the other dropped survives under the newer
     * stamp, and every later use skips the repair (#1381). Under the lock the stamp is read again
     * and the set collected afresh, so whoever goes last installs, and stamps, what it saw.
     * <p>
     * Containers without a stored fingerprint (pre-versioning) are skipped.
     * Returns true if a fix was applied, false if none was needed or it failed; a failure is
     * reported to {@code warn}, since anchors it was to revoke may still be trusted. A failure is
     * the guest's script failing, an {@link IncusException} or the lock not acquired in time; any
     * other exception propagates.
     */
    public static boolean fixContainerCaIfNeeded(IncusClient incus, String container, JqValue instance,
                                                 Consumer<String> warn) {
        return fixContainerCaIfNeeded(incus, container, instance, (TrustAnchors) null, null, warn);
    }

    /**
     * {@link #fixContainerCaIfNeeded(IncusClient, String, JqValue, Consumer)}, reusing a
     * {@link SpawnConfig} the caller already loaded for the unlocked check when {@code current} is
     * not provided. Under the lock a mismatch still collects afresh from disk.
     */
    public static boolean fixContainerCaIfNeeded(IncusClient incus, String container, JqValue instance,
                                                 SpawnConfig config, Consumer<String> warn) {
        return fixContainerCaIfNeeded(incus, container, instance, null, config, warn);
    }

    /**
     * {@link #fixContainerCaIfNeeded(IncusClient, String, JqValue, Consumer)}, comparing against a
     * set the caller already collected, such as a branch's preflight (#3382), or one collected here
     * when {@code current} is null. A stamp that matches it costs no read of the CA, config.yaml or
     * the host's anchors. A set to install is collected afresh under the lock, from a read of its own.
     */
    public static boolean fixContainerCaIfNeeded(IncusClient incus, String container, JqValue instance,
                                                 TrustAnchors current, Consumer<String> warn) {
        return fixContainerCaIfNeeded(incus, container, instance, current, null, warn);
    }

    private static boolean fixContainerCaIfNeeded(IncusClient incus, String container, JqValue instance,
                                                  TrustAnchors current, SpawnConfig config,
                                                  Consumer<String> warn) {
        try {
            // Unlocked, and from the caller's read when it has one: a stamp is written only once the
            // guest holds its set, and marked pending before anything there changes, so a match means
            // the guest holds the current set and costs nothing more
            var storedFp = instance != null
                    ? instance.getField("config").pathText(Metadata.CA_FINGERPRINT, "")
                    : incus.configGet(container, Metadata.CA_FINGERPRINT);
            if (storedFp.isEmpty()) return false;
            if (current == null) current = config != null ? collectTrustAnchors(config) : collectTrustAnchors();
            if (current.stamp().equals(storedFp)) return false;

            try (var lock = lockTrust(container)) {
                // The read above may predate another process's reconcile: read the stamp again
                storedFp = incus.configGet(container, Metadata.CA_FINGERPRINT);
                if (storedFp.isEmpty()) return false;
                var trust = collectTrustAnchors();
                var stamp = trust.stamp();
                if (stamp.equals(storedFp)) return false;

                // Until the guest holds the new set its stamp matches no set: a reconcile that fails
                // after removing the old anchors is retried, even once the set changes back. Not
                // empty, which would read as "built before stamps" and never be checked again.
                incus.configSet(container, Metadata.CA_FINGERPRINT, trust.caFingerprint() + "+pending");
                // Bounded: the guest is in use, and its root may hold what the script runs
                var result = GuestExec.in(incus, container).within(RECONCILE_LIMIT)
                        .root("sh", "-c", buildReconcileScript(trust.files(), trust.blocklist()))
                        .capture(RECONCILE_OUTPUT_BYTES).orThrow();
                if (result.exitCode() != 0) {
                    warn.accept(notUpdated(container, result.stderr().scrubbed().text(), "exit " + result.exitCode()));
                    return false;
                }
                incus.configSet(container, Metadata.CA_FINGERPRINT, stamp);
                return true;
            }
        } catch (ExecTimeLimitException e) {
            // Killed: the stamp still reads pending, so the next use tries again
            warn.accept(notUpdated(container, "the update did not finish within " + RECONCILE_LIMIT.toSeconds() + " s", ""));
            return false;
        } catch (IncusException | HostLock.HostLockException e) {
            // Incus unreachable or the lock not acquired in time: the stamp still differs from the
            // set (or reads pending), so the next use tries again. Anything else, such as a CA that
            // cannot be loaded, is not cured by retrying and propagates.
            warn.accept(notUpdated(container, e.getMessage(), e instanceof HostLock.HostLockException
                    ? "another isx process held the trust lock" : "the Incus request failed"));
            return false;
        }
    }

    /** {@code why}'s last line, at most 200 characters: an Incus error body or a script's stderr can run long. */
    private static String notUpdated(String container, String why, String fallback) {
        var line = why == null ? "" : why.strip().lines().reduce((first, last) -> last).orElse("");
        if (line.isEmpty()) line = fallback;
        if (line.length() > 200) line = line.substring(0, 200) + "...";
        return "could not update the trusted CAs in " + container + " (retried on next use): " + line;
    }

    /** A {@link #lockTrust} hold, released by closing it. */
    public interface TrustLock extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Hold the right to change {@code container}'s trust anchors and their stamp, against every
     * isx process on this host: whatever installs a set and stamps it takes this first. Waits at
     * most {@link #TRUST_LOCK_WAIT}; a lock file that cannot be used at all (a home on NFS without
     * lockd) degrades, with a warning once, to the in-process lock rather than to no repair. A name
     * no instance can have is held by nothing.
     *
     * @throws HostLock.HostLockException if another process holds it past the timeout
     */
    public static TrustLock lockTrust(String container) {
        if (!InstanceName.isValid(container)) return () -> {};
        return HostLock.acquireOrDegrade(trustLockFile(container), "updating the trusted CAs in " + container,
                ClientLog::debug, degraded -> Warnings.warn(lines(degraded)), TRUST_LOCK_WAIT)::close;
    }

    /**
     * How long {@link #lockTrust} waits: a holder may be inside a reconcile, which runs for up to
     * {@link #RECONCILE_LIMIT} and is waited on {@link IncusClient#EXEC_KILL_GRACE} after its kill,
     * on top of the usual stuck-holder margin ({@link HostLock#TIMEOUT}).
     */
    static final java.time.Duration TRUST_LOCK_WAIT =
            HostLock.TIMEOUT.plus(RECONCILE_LIMIT).plus(IncusClient.EXEC_KILL_GRACE);

    /** One file per instance name, kept: deleting it would let two processes lock different files. */
    static Path trustLockFile(String container) {
        return Environment.lockDir().resolve("trust").resolve(container + ".lock");
    }

    public PrivateKey caKey() {
        return caKey;
    }

    public X509Certificate caCert() {
        return caCert;
    }

    // --- Private helpers ---

    /**
     * Compute the key identifier per RFC 5280 §4.2.1.2 method 1: the SHA-1 of the
     * subjectPublicKey BIT STRING contents from SubjectPublicKeyInfo.
     * <p>
     * For RSA those contents are the PKCS#1 {@code RSAPublicKey} sequence, which is
     * cheaper to re-encode from the key than to locate by parsing the DER. This class
     * mints RSA keys throughout, so the cast holds — and fails loudly if that changes.
     */
    static byte[] computeKeyIdentifier(PublicKey key) throws Exception {
        var rsa = (RSAPublicKey) key;
        var subjectPublicKey = derSequence(concat(
                derInteger(rsa.getModulus()), derInteger(rsa.getPublicExponent())));
        return MessageDigest.getInstance("SHA-1").digest(subjectPublicKey);
    }

    /**
     * How many times this process has loaded the CA from its files, and scanned the host's anchors
     * for {@code host-ca.propagate}: a branch does each once (#3382), which
     * {@code BranchReadsCaOnceTest} counts here.
     */
    private static final java.util.concurrent.atomic.AtomicInteger LOADS = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger HOST_SCANS = new java.util.concurrent.atomic.AtomicInteger();

    /** {@link #LOADS}: how many times this process has loaded the CA from its files. */
    public static int loads() {
        return LOADS.get();
    }

    /** {@link #HOST_SCANS}: how many times this process has scanned the host's anchors. */
    public static int hostScans() {
        return HOST_SCANS.get();
    }

    private static CertificateAuthority load() throws Exception {
        LOADS.incrementAndGet();
        var key = loadPrivateKey(caKeyFile());
        X509Certificate cert;
        try {
            cert = loadCertificate(caCertFile());
        } catch (CertificateException e) {
            throw new DamagedCertificate(caCertFile());
        }
        // A crash between a new key landing and the old certificate's removal leaves a certificate
        // over a key that is gone: it signs nothing, so it is never served beside this key
        if (key instanceof java.security.interfaces.RSAPrivateCrtKey crt
                && !(cert.getPublicKey() instanceof RSAPublicKey pub && pub.getModulus().equals(crt.getModulus()))) {
            throw new StaleCertificate();
        }
        if (cert.getExtensionValue(SKI_OID) == null && !reissueFailed) {
            cert = reissueWithSki(key, cert);
        }
        return new CertificateAuthority(key, cert);
    }

    /**
     * Re-issue a pre-SKI CA certificate over its existing key pair, adding the
     * Subject Key Identifier extension.
     * <p>
     * Strict TLS validators (OpenSSL 3.5, and so Python 3.13+, which enables
     * {@code VERIFY_X509_STRICT} by default) reject a chain whose CA certificate has
     * no SKI — adding AKI/SKI to the leaves alone is not enough, because the trust
     * anchor itself is checked. CAs generated before that fix therefore have to be
     * re-issued, and only the certificate can change: the key pair is reused, so the
     * subject, the public key, and hence every leaf's Authority Key Identifier stay
     * valid. Already-issued leaf certs keep verifying and are not re-minted.
     * <p>
     * The re-issued certificate is a pure function of the old one and the key — same
     * subject, serial, and validity window, and RSA PKCS#1 v1.5 signatures are
     * deterministic — so two processes migrating concurrently write identical bytes.
     * Reusing the serial leaves the old and new certificates sharing an issuer/serial
     * pair, which is harmless here: the old one is superseded, and determinism is
     * worth more than uniqueness for a private self-signed root.
     * <p>
     * Best-effort: if the new certificate cannot be persisted, the old one is kept, so
     * the in-memory CA, which {@link #caCertPem()} hands containers, never disagrees with
     * {@code ca.crt} on disk, which the next process loads. A failure is not retried — {@code loadOrCreate()} runs several
     * times per command, and re-signing and re-warning on each would only add noise.
     */
    private static X509Certificate reissueWithSki(PrivateKey key, X509Certificate old) {
        try {
            var der = selfSignedCaCertDer(old.getPublicKey(), key,
                    old.getSubjectX500Principal().getEncoded(),
                    old.getNotBefore(), old.getNotAfter(), old.getSerialNumber());

            writeAtomically(caSupersededCertFile(), toPem("CERTIFICATE", old.getEncoded()));
            writeAtomically(caCertFile(), toPem("CERTIFICATE", der));

            // File-only: this runs under the TUI too, where stderr lands mid-render.
            ClientLog.warn("Upgraded the MITM CA certificate to include a Subject Key Identifier "
                    + "(required by strict TLS validators). The CA key is unchanged.");
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der));
        } catch (Exception e) {
            reissueFailed = true;
            ClientLog.warn("Could not upgrade the MITM CA certificate: " + e.getMessage());
            return old;
        }
    }

    /** Write {@code content} to {@code path} via a 0600 temp file, so readers never see a partial file or wider mode. */
    private static void writeAtomically(Path path, String content) throws IOException {
        HostFile.at(path).durable().followingLinks().ownerOnly().replace(content);
    }

    /**
     * Build the DER of a self-signed CA certificate: v3, basicConstraints CA:TRUE,
     * keyCertSign + cRLSign, and a Subject Key Identifier. Shared by first-time
     * generation and by {@link #reissueWithSki}, so both produce the same shape.
     */
    private static byte[] selfSignedCaCertDer(PublicKey pub, PrivateKey signingKey, byte[] subject,
                                              Date notBefore, Date notAfter, BigInteger serial)
            throws Exception {
        // keyCertSign (bit 5) | cRLSign (bit 6) → byte value 0x06, with 1 unused trailing bit
        var keyUsageBits = new byte[]{0x03, 0x02, 0x01, 0x06};

        var algId = sha256WithRsaAid();
        var tbsCert = derSequence(concat(
                derExplicit(0, derInteger(BigInteger.valueOf(2))),   // v3
                derInteger(serial),
                algId,
                subject,                                            // issuer = subject (self-signed)
                derSequence(concat(derUtcTime(notBefore), derUtcTime(notAfter))),
                subject,
                pub.getEncoded(),                                   // SubjectPublicKeyInfo
                derExplicit(3, derSequence(concat(
                        derExtension(oidBasicConstraints(), true,
                                derSequence(new byte[]{0x01, 0x01, (byte) 0xff})),
                        derExtension(oidKeyUsage(), true, keyUsageBits),
                        // No AKI: RFC 5280 §4.2.1.1 exempts self-signed certs.
                        derExtension(oidSubjectKeyIdentifier(), false,
                                derOctetString(computeKeyIdentifier(pub)))
                )))
        ));

        return signAndWrap(tbsCert, signingKey);
    }

    /** Sign a TBSCertificate and wrap it into the outer Certificate SEQUENCE. */
    private static byte[] signAndWrap(byte[] tbsCert, PrivateKey signingKey) throws Exception {
        var sig = java.security.Signature.getInstance("SHA256withRSA");
        sig.initSign(signingKey);
        sig.update(tbsCert);
        return derSequence(concat(tbsCert, sha256WithRsaAid(), derBitString(sig.sign())));
    }

    private static CertificateAuthority generate() throws Exception {
        return reported(CertificateAuthority::generateUnreported);
    }

    /** Issues a certificate again over the key on disk, whose certificate is missing (see {@link #loadOrCreate()}). */
    private static CertificateAuthority certify() throws Exception {
        return reported(CertificateAuthority::certifyUnreported);
    }

    private interface Making {
        CertificateAuthority make() throws Exception;
    }

    private static CertificateAuthority reported(Making making) throws Exception {
        BuildOutput.stepStart("Creating the isx proxy's certificate");
        try {
            var ca = making.make();
            BuildOutput.stepDone();
            return ca;
        } catch (Exception e) {
            BuildOutput.abandonStep();
            throw e;
        }
    }

    private static CertificateAuthority generateUnreported() throws Exception {
        OwnDirectory.create(caKeyFile().getParent());
        // A new key pair is a real rotation, not an SKI upgrade: drop any record of a
        // superseded cert so images built against it are not mistaken for repairable.
        HostFile.delete(caSupersededCertFile()).insideOwnDirectory().ifPresent();

        var keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        var keyPair = keyGen.generateKeyPair();

        // Made once, never over a key another isx made meanwhile: its certificate is then made
        // over that key, so the key and the certificate on disk always belong together
        if (!createOnce(caKeyFile(), toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded()))) {
            return HostFile.isAbsent(caCertFile()) ? certifyUnreported() : loadReplacingStale(CertificateAuthority::certifyUnreported);
        }
        // A certificate already there is kept only when it is over this key, as one another isx
        // made since the key landed is; one over a key that is gone, or damaged, signs nothing and
        // would be kept by the create below. Never deleted before the key landed: under a lock that
        // degraded, it may be another isx's certificate over the key that then wins
        if (!HostFile.isAbsent(caCertFile())) {
            X509Certificate there = null;
            try {
                there = loadCertificate(caCertFile());
            } catch (CertificateException | HostFile.Failure damaged) {
                // replaced below: one isx cannot read, such as a link to a missing target, signs nothing either
            }
            if (there != null && there.getPublicKey().equals(keyPair.getPublic())) {
                return new CertificateAuthority(keyPair.getPrivate(), there);
            }
            HostFile.delete(caCertFile()).insideOwnDirectory().ifPresent();
        }
        // Not reported: the live step around this, in generate(), says it is made (#2542)
        return withCertificate(keyPair.getPrivate(), keyPair.getPublic());
    }

    /**
     * A CA certificate isx reads but cannot parse beside a key it can: kept, as a corrupt CA has
     * always been, with the one command that makes it again over the same key.
     */
    static final class DamagedCertificate extends IOException {
        DamagedCertificate(Path cert) {
            super("isx could not use its CA certificate " + cert + ": it is not a certificate isx can read. "
                    + "Run rm -f " + dev.incusspawn.incus.Container.shellQuote(cert.toString())
                    + " so isx issues it again over the same key, which every instance keeps trusting.");
        }
    }

    /** A certificate on disk that is not over the key beside it. */
    private static final class StaleCertificate extends Exception {
        StaleCertificate() {
            super("the CA certificate is not over the CA key beside it", null, false, false);
        }
    }

    /** {@link #load()}, issuing the certificate again over the key when the one there is over another; under the lock. */
    private static CertificateAuthority loadReplacingStale(Making certifying) throws Exception {
        try {
            return load();
        } catch (StaleCertificate stale) {
            HostFile.delete(caCertFile()).insideOwnDirectory().ifPresent();
            return certifying.make();
        }
    }

    private static CertificateAuthority certifyUnreported() throws Exception {
        var key = loadPrivateKey(caKeyFile());
        return withCertificate(key, publicKeyOf(key));
    }

    /**
     * Writes a new certificate over {@code key} unless one is there, as another isx may have made
     * over the same key meanwhile; that one is then the CA's, so every process serves the same.
     */
    private static CertificateAuthority withCertificate(PrivateKey key, PublicKey pub) throws Exception {
        var notBefore = new Date(System.currentTimeMillis() - BACKDATE_MS);
        var expiry = new Date(notBefore.getTime() + 3650L * 24 * 60 * 60 * 1000);
        var certDer = selfSignedCaCertDer(pub, key, derDistinguishedName("incus-spawn MITM CA"),
                notBefore, expiry, new BigInteger(128, new SecureRandom()));
        if (!createOnce(caCertFile(), toPem("CERTIFICATE", certDer))) return load();
        var cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));
        return new CertificateAuthority(key, cert);
    }

    /** The public half of an RSA private key in its CRT form, as both of isx's PEM forms hold it. */
    private static PublicKey publicKeyOf(PrivateKey key) throws Exception {
        if (!(key instanceof java.security.interfaces.RSAPrivateCrtKey crt)) {
            throw new DamagedKey(caKeyFile(), "it holds no RSA public exponent, so its certificate cannot be made again");
        }
        return KeyFactory.getInstance("RSA").generatePublic(
                new java.security.spec.RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
    }

    private static boolean createOnce(Path path, String content) throws IOException {
        // A crash after the link leaves a second name for the file, the CA's private key included;
        // only an old one is taken, since a lock that degraded lets another maker run beside this one
        try {
            HostFile.removeStaleLeftovers(path);
        } catch (IOException e) {
            // Left for a later run
        }
        return HostFile.at(path).durable().followingLinks().ownerOnly().createOnce(content);
    }

    private static HostLock lockMaking() {
        return HostLock.acquireOrDegrade(Environment.lockDir().resolve(".ca.lock"),
                "making the isx proxy's certificate", waiting -> Warnings.warn(lines(waiting)),
                degraded -> Warnings.warn(lines(degraded)));
    }

    /** The largest private key file isx reads, the CA's and the proxy's leaf keys alike. */
    static final int MAX_KEY_BYTES = 64 * 1024;

    private static PrivateKey loadPrivateKey(Path path) throws Exception {
        byte[] raw;
        try {
            raw = OwnDirectory.readOwnerOnly(path, HostRouteSecret.ownUid(path.getParent()), MAX_KEY_BYTES, "isx");
        } catch (OwnDirectory.NotOwn e) {
            throw new IOException(path + " " + e.getMessage(), e);
        } catch (IOException e) {
            throw HostFile.failure("read", path, e);
        }
        var pem = new String(raw, StandardCharsets.UTF_8);
        var base64 = WHITESPACE_CHAR.matcher(PEM_ARMOR.matcher(pem).replaceAll("")).replaceAll("");
        try {
            var der = Base64.getDecoder().decode(base64);
            if (pem.contains("BEGIN RSA PRIVATE KEY")) {
                // PKCS#1 (legacy openssl genrsa output) — wrap in PKCS#8 envelope
                der = wrapPkcs1InPkcs8(der);
            }
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (IllegalArgumentException | java.security.spec.InvalidKeySpecException e) {
            throw new DamagedKey(path, "it is not an RSA private key isx can read");
        }
    }

    /**
     * A CA key isx read but cannot use: the one case where only the person can decide to make a
     * new CA, since every instance trusts the one this key signs for. The message names the files
     * to remove and what that costs.
     */
    static final class DamagedKey extends IOException {
        DamagedKey(Path key, String reason) {
            super("isx could not use its CA key " + key + ": " + reason + ". "
                    + "Every instance trusts that CA, so isx keeps it rather than making a new one. "
                    + "Run rm -f " + dev.incusspawn.incus.Container.shellQuote(key.toString()) + " "
                    + dev.incusspawn.incus.Container.shellQuote(key.resolveSibling("ca.crt").toString())
                    + " so isx makes a new CA. Templates built before then must be built again with isx build.");
        }
    }

    // Backward compat: existing CAs generated by older versions used openssl genrsa (PKCS#1)
    private static byte[] wrapPkcs1InPkcs8(byte[] pkcs1) {
        byte[] rsaOid = {0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86,
                (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01};
        byte[] algId = derSequence(concat(rsaOid, new byte[]{0x05, 0x00}));
        return derSequence(concat(derInteger(BigInteger.ZERO), algId, derOctetString(pkcs1)));
    }

    private static X509Certificate loadCertificate(Path path) throws Exception {
        // A link whose target is missing is named as one, never as a file that does not exist
        var certPem = HostFile.readIfPresent(path).orElseThrow(
                () -> HostFile.failure("read", path, new java.nio.file.NoSuchFileException(path.toString())));
        var certFactory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) certFactory.generateCertificate(
                new ByteArrayInputStream(certPem));
    }

    /**
     * A generated domain certificate and its private key.
     */
    public record CertEntry(PrivateKey key, X509Certificate cert) {}
}
