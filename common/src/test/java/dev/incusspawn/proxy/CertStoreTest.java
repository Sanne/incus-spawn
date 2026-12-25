package dev.incusspawn.proxy;

import dev.incusspawn.DerEncoder;
import dev.incusspawn.config.SpawnConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.incusspawn.DerEncoder.*;
import static org.junit.jupiter.api.Assertions.*;

class CertStoreTest {

    @TempDir
    Path tempHome;

    private String savedHome;

    @BeforeEach
    void redirectHome() {
        savedHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
    }

    @AfterEach
    void restoreHome() {
        if (savedHome != null) System.setProperty("user.home", savedHome);
    }

    @Test
    void fileNameEncodesWildcards() {
        assertEquals("github.com", CertStore.fileName("github.com"));
        assertEquals("_wildcard.github.com", CertStore.fileName("*.github.com"));
    }

    @Test
    void acceptsOnlyHostnamesBecauseNamesBecomeFileNames() {
        // SNI names reach this store (#783), so anything that could steer the path is refused.
        var store = new CertStore(CertificateAuthority.loadOrCreate());
        for (var bad : java.util.List.of("../../evil.com", "a/b.com", "..", "com", "*.", "a..b.com",
                "-a.com", "a.com/..", "**.a.com", "A.COM")) {
            assertThrows(IllegalArgumentException.class, () -> store.get(bad), bad);
        }
        assertNotNull(store.get("*.actions.githubusercontent.com"));
        assertTrue(Files.exists(SpawnConfig.configDir().resolve("certs")
                .resolve("_wildcard.actions.githubusercontent.com.crt")));
    }

    @Test
    void aCopyACrashLeftOfALeafIsRemovedWhenTheLeafIsSaved() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var certs = SpawnConfig.configDir().resolve("certs");
        new CertStore(ca).get("example.com");
        var key = Files.writeString(certs.resolve(".example.com.key.123.tmp"), "private key");
        var cert = Files.writeString(certs.resolve(".example.com.crt.456.tmp"), "certificate");
        var other = Files.writeString(certs.resolve(".example.org.key.789.tmp"), "another leaf's");
        Files.delete(certs.resolve("example.com.crt"));
        new CertStore(ca).get("example.com");
        assertFalse(Files.exists(key), "the key's copy goes");
        assertFalse(Files.exists(cert), "the certificate's copy goes");
        assertTrue(Files.exists(other), "another leaf's copy stays");
    }

    /**
     * The three names have one {@code hashCode}, so they share a bin of any map whatever its size,
     * and the one looked up is not the bin's first, which {@code computeIfAbsent} finds without a lock.
     */
    @Test
    void aNameInMemoryIsServedWhileAnotherIsMinted() throws Exception {
        var minting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = new CertStore(CertificateAuthority.loadOrCreate()) {
            @Override
            CertificateAuthority.CertEntry loadOrMint(String domain) {
                if (domain.equals("apc2.example.com")) {
                    minting.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return super.loadOrMint(domain);
            }
        };
        assertEquals("apap.example.com".hashCode(), "c2ap.example.com".hashCode());
        assertEquals("apap.example.com".hashCode(), "apc2.example.com".hashCode());
        store.get("apap.example.com");
        var minted = store.get("c2ap.example.com");
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var blocked = threads.submit(() -> store.get("apc2.example.com"));
                assertTrue(minting.await(10, TimeUnit.SECONDS), "the third name's mint started");
                assertSame(minted, threads.submit(() -> store.get("c2ap.example.com")).get(10, TimeUnit.SECONDS));
                assertFalse(blocked.isDone(), "the third name is still being minted");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void reuseKeepsSameCertAndNotBefore() {
        var ca = CertificateAuthority.loadOrCreate();

        var first = new CertStore(ca).get("example.com");
        // A fresh store instance (cold in-memory cache) must reload from disk,
        // not re-mint — this is what keeps notBefore stable across proxy restarts.
        var second = new CertStore(ca).get("example.com");

        assertEquals(first.cert().getSerialNumber(), second.cert().getSerialNumber(),
                "expected the persisted cert to be reused, not re-minted");
        assertEquals(first.cert().getNotBefore(), second.cert().getNotBefore());

        assertTrue(Files.exists(SpawnConfig.configDir().resolve("certs").resolve("example.com.crt")));
        assertTrue(Files.exists(SpawnConfig.configDir().resolve("certs").resolve("example.com.key")));
    }

    @Test
    void remintsWhenCaRotates() throws Exception {
        var ca1 = CertificateAuthority.loadOrCreate();
        var original = new CertStore(ca1).get("example.com");

        // Rotate the CA: drop the on-disk CA so loadOrCreate() generates a new one.
        Files.delete(SpawnConfig.configDir().resolve("ca.crt"));
        Files.delete(SpawnConfig.configDir().resolve("ca.key"));
        var ca2 = CertificateAuthority.loadOrCreate();
        assertNotEquals(ca1.caFingerprint(), ca2.caFingerprint());

        var reissued = new CertStore(ca2).get("example.com");
        assertNotEquals(original.cert().getSerialNumber(), reissued.cert().getSerialNumber(),
                "a leaf signed by the old CA must be re-minted under the new CA");
        // The reissued leaf must verify against the new CA.
        assertDoesNotThrow(() -> reissued.cert().verify(ca2.caCert().getPublicKey()));
    }

    @Test
    void notBeforeIsBackdatedForFreshMint() {
        var ca = CertificateAuthority.loadOrCreate();
        var entry = new CertStore(ca).get("fresh.example.com");
        // Freshly minted certs are backdated to tolerate clock skew, so notBefore
        // is comfortably in the past relative to now.
        assertTrue(entry.cert().getNotBefore().toInstant().isBefore(java.time.Instant.now().minusSeconds(3600)),
                "notBefore should be backdated well before now");
    }

    @Test
    void leafCertHasAkiAndSki() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var entry = new CertStore(ca).get("aki-ski.example.com");
        var cert = entry.cert();

        assertNotNull(cert.getExtensionValue(DerEncoder.SKI_OID),
                "leaf cert must have Subject Key Identifier");

        // Tie the leaf's AKI to the key identifier the CA actually publishes in its own
        // SKI, rather than to computeKeyIdentifier() — comparing that method against
        // itself would pass even if its DER offset arithmetic were wrong.
        // CA SKI extension value:  OCTET STRING { OCTET STRING(20) keyId }
        var caSki = ca.caCert().getExtensionValue(DerEncoder.SKI_OID);
        assertArrayEquals(new byte[]{0x04, 0x16, 0x04, 0x14},
                java.util.Arrays.copyOf(caSki, 4), "unexpected SKI DER encoding");
        var caKeyId = java.util.Arrays.copyOfRange(caSki, 4, caSki.length);

        assertArrayEquals(derOctetString(derAuthorityKeyIdentifier(caKeyId)),
                cert.getExtensionValue(DerEncoder.AKI_OID),
                "the leaf's AKI must name the CA's published key identifier");
    }


    @Test
    void remintsLegacyCertWithoutAki() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();

        // Build a leaf cert the way the old code did: basicConstraints + SAN only,
        // no AKI/SKI. This simulates what's on disk after an upgrade.
        var domain = "legacy.example.com";
        var keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        var keyPair = keyGen.generateKeyPair();
        var notBefore = new Date(System.currentTimeMillis() - 86400_000L);
        var expiry = new Date(notBefore.getTime() + 366L * 24 * 60 * 60 * 1000);
        var serial = new BigInteger(128, new SecureRandom());
        var algId = sha256WithRsaAid();
        var tbsCert = derSequence(concat(
                derExplicit(0, derInteger(BigInteger.valueOf(2))),
                derInteger(serial),
                algId,
                ca.caCert().getSubjectX500Principal().getEncoded(),
                derSequence(concat(derUtcTime(notBefore), derUtcTime(expiry))),
                derDistinguishedName(domain),
                keyPair.getPublic().getEncoded(),
                derExplicit(3, derSequence(concat(
                        derExtension(oidBasicConstraints(), true,
                                derSequence(new byte[]{0x01, 0x01, 0x00})),
                        derExtension(oidSubjectAltName(), false,
                                derSequence(derDnsName(domain)))
                )))
        ));
        var sig = java.security.Signature.getInstance("SHA256withRSA");
        sig.initSign(ca.caKey());
        sig.update(tbsCert);
        var certDer = derSequence(concat(tbsCert, algId, derBitString(sig.sign())));
        var legacyCert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));

        // Sanity: the handcrafted cert has no AKI or SKI
        assertNull(legacyCert.getExtensionValue(DerEncoder.AKI_OID));
        assertNull(legacyCert.getExtensionValue(DerEncoder.SKI_OID));

        // Persist it to the cert store directory, mimicking the old proxy
        var certsDir = SpawnConfig.configDir().resolve("certs");
        Files.createDirectories(certsDir);
        Files.writeString(certsDir.resolve(domain + ".crt"),
                toPem("CERTIFICATE", legacyCert.getEncoded()));
        Files.writeString(certsDir.resolve(domain + ".key"),
                toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded()));

        // A fresh CertStore must reject the legacy cert and re-mint
        var reminted = new CertStore(ca).get(domain);
        assertNotEquals(serial, reminted.cert().getSerialNumber(),
                "legacy cert without AKI/SKI must be re-minted, not reused");
        assertNotNull(reminted.cert().getExtensionValue(DerEncoder.AKI_OID),
                "re-minted cert must have AKI");
        assertNotNull(reminted.cert().getExtensionValue(DerEncoder.SKI_OID),
                "re-minted cert must have SKI");
    }

    @Test
    void persistsLeafKeyOwnerOnlyAndRemintsLooseOrSymlinkedKey() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var domain = "owner-only.example.com";
        var first = new CertStore(ca).get(domain);

        var certsDir = SpawnConfig.configDir().resolve("certs");
        var keyFile = certsDir.resolve(domain + ".key");
        if (dev.incusspawn.OwnDirectory.isPosix(keyFile)) {
            assertEquals(dev.incusspawn.OwnDirectory.OWNER_ONLY_FILE,
                    Files.getPosixFilePermissions(keyFile),
                    "leaf private key must be created owner-only (0600)");
            assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(certsDir),
                    "certs directory must be created owner-only (0700)");

            // Widening permissions on the leaf key must prevent reuse and re-mint an owner-only replacement
            Files.setPosixFilePermissions(keyFile,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            var reminted = new CertStore(ca).get(domain);
            assertNotEquals(first.cert().getSerialNumber(), reminted.cert().getSerialNumber(),
                    "a world-readable leaf key must be rejected and re-minted");
            assertEquals(dev.incusspawn.OwnDirectory.OWNER_ONLY_FILE,
                    Files.getPosixFilePermissions(keyFile),
                    "re-minted leaf key must be replaced atomically as owner-only");
        }

        // A symlinked leaf key must neither be loaded nor overwritten through the symlink
        var outside = tempHome.resolve("outside.key");
        Files.writeString(outside, "untouched");
        Files.delete(keyFile);
        Files.createSymbolicLink(keyFile, outside);

        var fresh = new CertStore(ca).get(domain);
        assertNotEquals(first.cert().getSerialNumber(), fresh.cert().getSerialNumber());
        assertEquals("untouched", Files.readString(outside),
                "persist must never write through a symlink in the certs directory");
        assertTrue(Files.isSymbolicLink(keyFile), "symlink must not be followed");
    }

    @Test
    void remintsWhenTheKeyIsNotTheCerts() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var certsDir = SpawnConfig.configDir().resolve("certs");
        var first = new CertStore(ca).get("a.example.com");
        new CertStore(ca).get("b.example.com");

        // A persist interrupted between its two renames: the cert is new, the key is another's.
        Files.copy(certsDir.resolve("b.example.com.key"), certsDir.resolve("a.example.com.key"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        var reloaded = new CertStore(ca).get("a.example.com");
        assertNotEquals(first.cert().getSerialNumber(), reloaded.cert().getSerialNumber(),
                "a cert beside a key that is not its own must be re-minted");
        assertEquals(((java.security.interfaces.RSAKey) reloaded.key()).getModulus(),
                ((java.security.interfaces.RSAKey) reloaded.cert().getPublicKey()).getModulus());
    }

    @Test
    void narrowsAnExistingCertsDirectory() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var certsDir = SpawnConfig.configDir().resolve("certs");
        Files.createDirectories(certsDir);
        if (!dev.incusspawn.OwnDirectory.isPosix(certsDir)) return;
        Files.setPosixFilePermissions(certsDir, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));

        new CertStore(ca).get("listed.example.com");

        assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
                Files.getPosixFilePermissions(certsDir),
                "the file names list intercepted domains, so the directory is the owner's alone");
    }
}
