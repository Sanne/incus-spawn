package dev.incusspawn.proxy;

import dev.incusspawn.DerEncoder;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.HostLockWaiter;
import dev.incusspawn.util.MacKeychainTrust;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.TreeMap;
import java.util.function.Supplier;

import static dev.incusspawn.DerEncoder.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * Covers the upgrade of CA certificates generated before Subject Key Identifiers
 * were added — the case every existing install lands in, and the one CI's
 * always-fresh {@code isx init} never exercises.
 */
class CertificateAuthorityTest {

    @TempDir
    Path tempHome;

    private String savedHome;

    private final List<Path> savedTrustPaths = CertificateAuthority.hostTrustPaths;
    private final Path savedDebianDir = CertificateAuthority.hostDebianLocalCaDir;
    private final Supplier<MacKeychainTrust.Trust> savedKeychain = CertificateAuthority.hostKeychain;

    @BeforeEach
    void redirectHome() {
        savedHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        // Two trust paths, as the administrator's and the packages' of one distro
        CertificateAuthority.hostTrustPaths = List.of(tempHome.resolve("etc-source"), tempHome.resolve("usr-source"));
        CertificateAuthority.hostDebianLocalCaDir = tempHome.resolve("local-ca-certificates");
        // Never the Keychain of the Mac running the tests
        CertificateAuthority.hostKeychain = () -> MacKeychainTrust.Trust.NONE;
    }

    @AfterEach
    void restoreHome() {
        if (savedHome != null) System.setProperty("user.home", savedHome);
        CertificateAuthority.hostTrustPaths = savedTrustPaths;
        CertificateAuthority.hostDebianLocalCaDir = savedDebianDir;
        CertificateAuthority.hostKeychain = savedKeychain;
    }

    @Test
    void freshCaHasSki() {
        var ca = CertificateAuthority.loadOrCreate();
        assertNotNull(ca.caCert().getExtensionValue(DerEncoder.SKI_OID),
                "a newly generated CA cert must carry a Subject Key Identifier");
        assertEquals("", CertificateAuthority.supersededCaFingerprint(),
                "a CA that was never re-issued has no superseded fingerprint");
    }

    @Test
    void legacyCaIsReissuedOverTheSameKey() throws Exception {
        var legacyCert = writeLegacyCa();

        var ca = CertificateAuthority.loadOrCreate();
        var upgraded = ca.caCert();

        assertNotNull(upgraded.getExtensionValue(DerEncoder.SKI_OID),
                "the re-issued CA cert must carry a Subject Key Identifier");
        assertArrayEquals(legacyCert.getPublicKey().getEncoded(), upgraded.getPublicKey().getEncoded(),
                "the CA key pair must be reused, so existing leaf certs stay valid");
        assertEquals(legacyCert.getSubjectX500Principal(), upgraded.getSubjectX500Principal());
        assertEquals(legacyCert.getNotBefore(), upgraded.getNotBefore(),
                "re-issuing must not reset the validity window");
        assertEquals(legacyCert.getNotAfter(), upgraded.getNotAfter());
        // Self-signed roots are exempt from AKI (RFC 5280 §4.2.1.1) and OpenSSL's
        // strict mode only demands SKI of them.
        assertNull(upgraded.getExtensionValue(DerEncoder.AKI_OID));
        upgraded.verify(upgraded.getPublicKey());
    }

    @Test
    void reissuedCaIsPersistedAndSupersedesTheOldOne() throws Exception {
        var legacyCert = writeLegacyCa();
        var legacyFp = fingerprint(legacyCert);

        var ca = CertificateAuthority.loadOrCreate();

        assertEquals(legacyFp, CertificateAuthority.supersededCaFingerprint(),
                "the replaced cert must be recorded so images built against it are recognised");
        assertNotEquals(legacyFp, ca.caFingerprint());
        // The re-issued cert must reach ca.crt, which the next process loads: the containers it
        // stamps must not be handed a cert that disagrees with this one's fingerprint.
        var onDisk = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(Files.readAllBytes(tempHome.resolve(".config/incus-spawn/ca.crt"))));
        assertEquals(ca.caFingerprint(), fingerprint(onDisk));
    }

    @Test
    void reissueIsDeterministicAndIdempotent() throws Exception {
        writeLegacyCa();

        var first = CertificateAuthority.loadOrCreate().caFingerprint();
        var second = CertificateAuthority.loadOrCreate().caFingerprint();

        assertEquals(first, second,
                "re-issuing is a pure function of the old cert and key, so concurrent "
                        + "migrations converge and a second load is a no-op");
    }

    @Test
    void trustSnapshotClassifiesStoredFingerprints() throws Exception {
        var legacyFp = fingerprint(writeLegacyCa());
        var stamp = CertificateAuthority.collectTrustAnchors().stamp();

        var trust = CertificateAuthority.CaTrust.snapshot();
        assertEquals(CertificateAuthority.CaStatus.CURRENT, trust.classify(stamp));
        assertEquals(CertificateAuthority.CaStatus.REPAIRABLE, trust.classify(legacyFp),
                "an image built against the cert we re-issued is repairable, not foreign");
        assertEquals(CertificateAuthority.CaStatus.FOREIGN, trust.classify("deadbeef"));
        assertEquals(CertificateAuthority.CaStatus.UNKNOWN, trust.classify(""));
        assertEquals(CertificateAuthority.CaStatus.UNKNOWN, trust.classify(null));
    }

    @Test
    void withoutHostAnchorsTheStampIsTheCasFingerprint() {
        // As every image was stamped before host anchors: those images stay current, and none
        // is reconciled on its first use after the upgrade
        var ca = CertificateAuthority.loadOrCreate();
        assertEquals(ca.caFingerprint(), CertificateAuthority.collectTrustAnchors().stamp());
    }

    @Test
    void changedHostAnchorsLeaveAnImageBuiltAgainstThisCaBranchable() throws Exception {
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        writeHostAnchor("corp-a.crt", selfSigned("corp root a"));
        var built = CertificateAuthority.collectTrustAnchors().stamp();

        writeHostAnchor("corp-b.crt", selfSigned("corp root b"));
        var now = CertificateAuthority.collectTrustAnchors().stamp();

        assertNotEquals(built, now, "the instance must be reconciled to the new set");
        assertTrue(built.startsWith(ca.caFingerprint() + "+"), built);
        assertEquals(CertificateAuthority.CaStatus.CURRENT, CertificateAuthority.CaTrust.snapshot().classify(built),
                "a template built against this CA is not foreign because a host anchor was added");
    }

    @Test
    void anImageBuiltWithHostAnchorsAgainstTheSupersededCaIsRepairable() throws Exception {
        var legacyFp = fingerprint(writeLegacyCa());
        assertEquals(CertificateAuthority.CaStatus.REPAIRABLE,
                CertificateAuthority.CaTrust.snapshot().classify(legacyFp + "+0123abcd"));
    }

    @Test
    void rotatingTheCaClearsTheSupersededRecord() throws Exception {
        writeLegacyCa();
        var upgraded = CertificateAuthority.loadOrCreate();
        assertNotEquals("", CertificateAuthority.supersededCaFingerprint());

        // A genuine rotation: drop the CA so a new key pair is generated.
        Files.delete(SpawnConfig.configDir().resolve("ca.crt"));
        Files.delete(SpawnConfig.configDir().resolve("ca.key"));
        var rotated = CertificateAuthority.loadOrCreate();

        assertNotEquals(upgraded.caFingerprint(), rotated.caFingerprint());
        assertEquals("", CertificateAuthority.supersededCaFingerprint(),
                "a rotation must not leave a record that makes stale images look repairable");
    }

    @Test
    void aMissingCertificateIsIssuedAgainOverTheKeyItKeeps() throws Exception {
        var original = CertificateAuthority.loadOrCreate();
        var dir = SpawnConfig.configDir();
        var key = dir.resolve("ca.key");
        var keyBytes = Files.readAllBytes(key);
        Files.delete(dir.resolve("ca.crt"));

        var again = CertificateAuthority.loadOrCreate();

        assertArrayEquals(keyBytes, Files.readAllBytes(key), "the key every leaf is signed with is kept");
        assertEquals(original.caCert().getPublicKey(), again.caCert().getPublicKey());
        assertEquals(again.caFingerprint(), CertificateAuthority.loadOrCreate().caFingerprint(),
                "the certificate issued again is the one on disk");
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(dir.resolve("ca.crt"))));
        try (var left = Files.list(dir)) {
            assertEquals(List.of(), left.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList(),
                    "no temporary file is left behind");
        }
    }

    @Test
    void aDamagedKeyWithoutItsCertificateIsKeptAndTheFixNamed() throws Exception {
        CertificateAuthority.loadOrCreate();
        var dir = SpawnConfig.configDir();
        var key = dir.resolve("ca.key");
        Files.writeString(key, "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n");
        var damaged = Files.readAllBytes(key);
        Files.delete(dir.resolve("ca.crt"));

        var e = assertThrows(RuntimeException.class, CertificateAuthority::loadOrCreate);

        assertTrue(e.getMessage().startsWith("isx could not use its CA key " + key), e.getMessage());
        assertTrue(e.getMessage().contains("Run rm -f '" + key + "' '" + dir.resolve("ca.crt") + "' so isx makes a new CA"),
                e.getMessage());
        assertArrayEquals(damaged, Files.readAllBytes(key), "only the person decides to make a new CA");
        assertFalse(Files.exists(dir.resolve("ca.crt")));
    }

    @Test
    void aCertificateLeftWithoutItsKeyIsReplacedByTheNewKeys() throws Exception {
        var old = CertificateAuthority.loadOrCreate();
        var dir = SpawnConfig.configDir();
        Files.delete(dir.resolve("ca.key"));

        var made = CertificateAuthority.loadOrCreate();

        assertNotEquals(old.caCert().getPublicKey(), made.caCert().getPublicKey());
        assertEquals(made.caFingerprint(), CertificateAuthority.loadOrCreate().caFingerprint(),
                "the certificate on disk is over the new key");
    }

    @Test
    void aCertificateOverAnotherKeyIsIssuedAgainOverTheKeyThere() throws Exception {
        CertificateAuthority.loadOrCreate();
        var dir = SpawnConfig.configDir();
        var stale = Files.readAllBytes(dir.resolve("ca.crt"));
        Files.delete(dir.resolve("ca.key"));
        Files.delete(dir.resolve("ca.crt"));
        var made = CertificateAuthority.loadOrCreate();
        var key = Files.readAllBytes(dir.resolve("ca.key"));
        // as a crash between the new key landing and the old certificate's removal leaves them
        Files.write(dir.resolve("ca.crt"), stale);

        var loaded = CertificateAuthority.loadOrCreate();

        assertArrayEquals(key, Files.readAllBytes(dir.resolve("ca.key")), "the key is kept");
        assertEquals(made.caCert().getPublicKey(), loaded.caCert().getPublicKey());
        assertFalse(java.util.Arrays.equals(stale, Files.readAllBytes(dir.resolve("ca.crt"))));
    }

    @Test
    void aKeyLinkedToAMissingTargetIsRefusedAndNeverMadeAgain() throws Exception {
        var dir = SpawnConfig.configDir();
        Files.createDirectories(dir);
        var target = dir.getParent().resolve("dotfiles/ca.key");
        Files.createSymbolicLink(dir.resolve("ca.key"), target);

        var e = assertThrows(RuntimeException.class, CertificateAuthority::loadOrCreate);

        // The key is read only as a regular file of this user's, so a link is refused as one
        assertTrue(e.getMessage().contains(dir.resolve("ca.key") + " is a link"), e.getMessage());
        assertTrue(Files.isSymbolicLink(dir.resolve("ca.key")), "the link is kept");
        assertFalse(Files.exists(target.getParent()), "nothing is written at the link's end");
        assertFalse(Files.exists(dir.resolve("ca.crt"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aCaInADirectoryIsxCannotLookInIsNamedWithItsFix() throws Exception {
        CertificateAuthority.loadOrCreate();
        var dir = SpawnConfig.configDir();
        var key = Files.readAllBytes(dir.resolve("ca.key"));
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        try {
            // Root, or any process with CAP_DAC_OVERRIDE, looks in it anyway
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(dir.resolve("ca.key")));
            var e = assertThrows(RuntimeException.class, CertificateAuthority::loadOrCreate);
            assertTrue(e.getMessage().contains("Run chmod u+rwx '" + dir.toRealPath() + "'"), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
        assertArrayEquals(key, Files.readAllBytes(dir.resolve("ca.key")), "the key every instance trusts is kept");
    }

    @Test
    void aCertificateLinkedToAMissingTargetIsNamedAsOne() throws Exception {
        CertificateAuthority.loadOrCreate();
        var dir = SpawnConfig.configDir();
        var key = Files.readAllBytes(dir.resolve("ca.key"));
        Files.delete(dir.resolve("ca.crt"));
        Files.createSymbolicLink(dir.resolve("ca.crt"), dir.getParent().resolve("dotfiles/ca.crt"));

        var e = assertThrows(RuntimeException.class, CertificateAuthority::loadOrCreate);

        assertTrue(e.getMessage().contains("which does not exist"), e.getMessage());
        assertTrue(Files.isSymbolicLink(dir.resolve("ca.crt")), "the link is kept");
        assertArrayEquals(key, Files.readAllBytes(dir.resolve("ca.key")));
        assertFalse(Files.exists(dir.getParent().resolve("dotfiles")), "nothing is written at the link's end");
    }

    @Test
    void corruptCaCertSurfacesAsAnError() throws Exception {
        writeLegacyCa();
        var certFile = SpawnConfig.configDir().resolve("ca.crt");
        Files.writeString(certFile, "-----BEGIN CERTIFICATE-----\nnot a cert\n-----END CERTIFICATE-----\n");

        var corrupt = Files.readAllBytes(certFile);
        var e = assertThrows(RuntimeException.class, CertificateAuthority::loadOrCreate,
                "a corrupt CA must surface as an error, not be silently regenerated");
        assertTrue(e.getMessage().contains("Run rm -f '" + certFile + "' so isx issues it again over the same key"),
                e.getMessage());
        assertArrayEquals(corrupt, Files.readAllBytes(certFile), "the person decides");
        assertEquals("", CertificateAuthority.supersededCaFingerprint(),
                "nothing was superseded, so no backup must be left behind");
    }

    @Test
    void refusesWorldReadableOrSymlinkedCaKey() throws Exception {
        CertificateAuthority.loadOrCreate();
        var key = SpawnConfig.configDir().resolve("ca.key");
        if (dev.incusspawn.OwnDirectory.isPosix(key)) {
            Files.setPosixFilePermissions(key,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            var loose = assertThrows(RuntimeException.class, CertificateAuthority::loadOrCreate);
            assertTrue(loose.getMessage().contains("chmod 600"), loose.getMessage());
        }

        var outside = tempHome.resolve("outside-ca.key");
        Files.move(key, outside);
        if (dev.incusspawn.OwnDirectory.isPosix(outside)) {
            Files.setPosixFilePermissions(outside, dev.incusspawn.OwnDirectory.OWNER_ONLY_FILE);
        }
        Files.createSymbolicLink(key, outside);
        var linked = assertThrows(RuntimeException.class, CertificateAuthority::loadOrCreate);
        assertTrue(linked.getMessage().contains("is a link"), linked.getMessage());
    }

    // --- Trust anchors ---

    @Test
    void collectTrustAnchorsIncludesMitmCa() {
        var ca = CertificateAuthority.loadOrCreate();
        var anchors = CertificateAuthority.collectTrustAnchors().files();
        var expectedKey = "isx-" + ca.caFingerprint() + ".crt";
        assertTrue(anchors.containsKey(expectedKey),
                "trust anchors must include the MITM CA keyed by its DER fingerprint");
        assertEquals(ca.caCertPem().strip(), anchors.get(expectedKey));
    }

    @Test
    void collectTrustAnchorsCreatesTheCaWhenThereIsNone() {
        // A build installs the set into a fresh image: it must hold the CA the proxy will sign with
        assertFalse(CertificateAuthority.exists());
        var trust = CertificateAuthority.collectTrustAnchors();
        assertTrue(CertificateAuthority.exists());
        assertEquals(CertificateAuthority.currentCaFingerprint(), trust.caFingerprint());
    }

    @Test
    void hostAnchorsAreKeyedBySha256AndInvalidOnesSkipped() throws Exception {
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var corp = selfSigned("corp root");
        writeHostAnchor("Corp Root CA.crt", corp);
        writeHostAnchor("x;touch pwned;.pem", corp);
        writeHostAnchor("garbage.crt", "not a certificate");
        writeHostAnchor("readme.txt", corp);
        writeHostAnchor("local.crt", ca.caCertPem());

        var files = CertificateAuthority.collectTrustAnchors().files();
        assertEquals(java.util.Set.of("isx-" + ca.caFingerprint() + ".crt", "isx-" + fingerprint(parse(corp)) + ".crt"),
                files.keySet(), "the host's file names never reach the guest");
    }

    @Test
    void onlyReEncodedCertificatesReachTheGuest() throws Exception {
        // The guest gets what the host's files hold as certificates, never the files: a key
        // saved beside a cert would otherwise be world-readable in every instance
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var corp = selfSigned("corp root");
        // Generated, not a literal: a PEM key block in the source is what secret scanners flag
        var keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        var key = toPem("PRIVATE KEY", keyGen.generateKeyPair().getPrivate().getEncoded());
        writeHostAnchor("with-key.pem", corp + key);
        var a = selfSigned("bundle root a");
        var b = selfSigned("bundle root b");
        writeHostAnchor("bundle.pem", "Bag Attributes\r\n    friendlyName: corp\r\n" + a.replace("\n", "\r\n") + b);

        var files = CertificateAuthority.collectTrustAnchors().files();
        for (var content : files.values()) {
            assertFalse(content.contains("PRIVATE KEY"), content);
            assertFalse(content.contains("Bag Attributes"), content);
            assertFalse(content.contains("\r"), "re-encoded, not copied");
        }
        assertEquals(java.util.Set.of("isx-" + ca.caFingerprint() + ".crt",
                        "isx-" + fingerprint(parse(a)) + ".crt", "isx-" + fingerprint(parse(b)) + ".crt"),
                files.keySet(), "each certificate of a bundle is an anchor; a file holding a key is refused");
        assertEquals(toPem("CERTIFICATE", parse(b).getEncoded()).strip(),
                files.get("isx-" + fingerprint(parse(b)) + ".crt").strip());
    }

    @Test
    void theStampChangesOnlyWithTheCertificates() throws Exception {
        propagateHostAnchors();
        var corp = selfSigned("corp root");
        writeHostAnchor("corp.pem", corp);
        var before = CertificateAuthority.collectTrustAnchors().stamp();
        writeHostAnchor("corp.pem", "# corporate root\r\n" + corp.replace("\n", "\r\n"));
        assertEquals(before, CertificateAuthority.collectTrustAnchors().stamp(),
                "comments and line endings are not a different trust set");
    }

    @Test
    void hostAnchorsAreIgnoredUnlessPropagationIsOn() throws Exception {
        CertificateAuthority.loadOrCreate();
        writeHostAnchor("corp.crt", selfSigned("corp root"));
        assertEquals(1, CertificateAuthority.collectTrustAnchors().files().size());
    }

    @Test
    void theKeychainsAdminTrustedCasArePropagatedLessItsDenies() throws Exception {
        // On macOS an inspection CA is in the Keychain, not in an anchors directory (#1530)
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var inspecting = parse(selfSigned("inspection root"));
        var deniedInDir = parse(selfSigned("denied root"));
        writeHostAnchor("denied.crt", toPem("CERTIFICATE", deniedInDir.getEncoded()));
        var deniedTrusted = parse(selfSigned("denied keychain root"));
        CertificateAuthority.hostKeychain = () -> new MacKeychainTrust.Trust(List.of(inspecting, deniedTrusted),
                Set.of(MacKeychainTrust.sha1(deniedInDir), MacKeychainTrust.sha1(deniedTrusted)), null);

        var trust = CertificateAuthority.collectTrustAnchors();
        assertEquals(Set.of("isx-" + ca.caFingerprint() + ".crt", "isx-" + fingerprint(inspecting) + ".crt"),
                trust.files().keySet(), "the Keychain's admin-trusted CA, and nothing it denies");
        // Trusted for TLS alone, as the Keychain trusts it for SSL: the bytes `openssl x509 -addtrust serverAuth
        // -addtrust clientAuth -trustout` appends, which p11-kit extracts into the TLS bundle and no other
        var tlsOnly = HexFormat.of().parseHex("3016301406082b0601050507030106082b06010505070302");
        assertEquals(toPem("TRUSTED CERTIFICATE", concat(inspecting.getEncoded(), tlsOnly)).strip(),
                trust.files().get("isx-" + fingerprint(inspecting) + ".crt"));
        assertNotEquals(ca.caFingerprint(), trust.stamp(), "a Keychain CA is a host anchor, so instances are reconciled");
    }

    @Test
    void theKeychainIsNotReadUnlessPropagationIsOn() {
        CertificateAuthority.loadOrCreate();
        CertificateAuthority.hostKeychain = () -> { throw new AssertionError("read without host-ca.propagate"); };
        assertEquals(1, CertificateAuthority.collectTrustAnchors().files().size());
    }

    @Test
    void aKeychainNotFullyReadAddsNothing() throws Exception {
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var corp = parse(selfSigned("corp root"));
        writeHostAnchor("corp.crt", toPem("CERTIFICATE", corp.getEncoded()));
        // A failed read keeps the denies it could read; whatever it calls trusted is not used
        var denied = parse(selfSigned("denied root"));
        writeHostAnchor("denied.crt", toPem("CERTIFICATE", denied.getEncoded()));
        var partlyRead = parse(selfSigned("partly read root"));
        CertificateAuthority.hostKeychain = () -> new MacKeychainTrust.Trust(List.of(partlyRead), Set.of(MacKeychainTrust.sha1(denied)), "timed out");

        assertEquals(Set.of("isx-" + ca.caFingerprint() + ".crt", "isx-" + fingerprint(corp) + ".crt"),
                CertificateAuthority.collectTrustAnchors().files().keySet(), "its denies still apply");
    }

    @Test
    void theStampIsDeterministic() throws Exception {
        propagateHostAnchors();
        writeHostAnchor("corp.crt", selfSigned("corp root"));
        assertEquals(CertificateAuthority.collectTrustAnchors().stamp(),
                CertificateAuthority.collectTrustAnchors().stamp());
    }

    @Test
    void buildReconcileScriptCleansOldNamesAndWritesNewOnes() {
        var anchors = new TreeMap<String, String>();
        anchors.put("isx-abc.crt", "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----");
        var script = CertificateAuthority.buildReconcileScript(anchors, new TreeMap<>());
        assertTrue(script.contains("rm -f"));
        assertTrue(script.contains("incus-spawn-mitm.crt"));
        assertTrue(script.contains("isx-abc.crt"));
        assertTrue(script.contains("update-ca-trust"));
        assertTrue(script.startsWith("set -e\n"), "a failed write must fail the script");
    }

    @Test
    void reconcileRemovesOnlyTheAnchorsIsxNamed(@TempDir Path guest) throws Exception {
        // The guest's anchors directory also holds files isx did not write: only the legacy
        // proxy CA name and isx-<sha256>.crt are isx's to remove, even with propagation off.
        // No two names differ only in case: macOS's default filesystem would make them one file.
        var managed = "isx-" + "0123456789abcdef".repeat(4) + ".crt";
        var kept = new String[] {"isx-company.crt", "isx-" + "ABCDEF0123456789".repeat(4) + ".crt",
                "isx-" + "0123456789abcdef".repeat(4) + "0.crt", "corp.crt"};
        Files.writeString(guest.resolve("incus-spawn-mitm.crt"), "old");
        Files.writeString(guest.resolve(managed), "removed CA");
        for (var name : kept) Files.writeString(guest.resolve(name), "custom");

        var current = "isx-" + "f".repeat(64) + ".crt";
        runReconcile(guest, current);

        assertFalse(Files.exists(guest.resolve("incus-spawn-mitm.crt")));
        assertFalse(Files.exists(guest.resolve(managed)), "a CA taken off the host must leave the guest");
        assertEquals("PEM\n", Files.readString(guest.resolve(current)));
        for (var name : kept) {
            assertEquals("custom", Files.readString(guest.resolve(name)), name + " is not isx's");
        }
    }

    @Test
    void reconcileSucceedsOnAGuestWithNoManagedAnchors(@TempDir Path guest) throws Exception {
        // A fresh base image holds none: a pattern matching nothing must not reach rm as a path
        var current = "isx-" + "f".repeat(64) + ".crt";
        runReconcile(guest, current);
        assertEquals("PEM\n", Files.readString(guest.resolve(current)));
    }

    /** Runs the reconcile script for a set holding {@code anchor} against {@code guest} as the anchors directory. */
    private static void runReconcile(Path guest, String anchor) throws Exception {
        runReconcile(guest, guest.resolveSibling("unused-blocklist"), new TreeMap<>(Map.of(anchor, "PEM")), new TreeMap<>());
    }

    /** Runs the reconcile script for {@code anchors} and {@code blocklist} against the two directories given for the guest's. */
    private static void runReconcile(Path anchorsDir, Path blocklistDir, TreeMap<String, String> anchors,
                                     TreeMap<String, String> blocklist) throws Exception {
        var script = CertificateAuthority.buildReconcileScript(anchors, blocklist)
                .replace("/etc/pki/ca-trust/source/anchors/", anchorsDir + "/")
                .replace("/etc/pki/ca-trust/source/blocklist/", blocklistDir + "/")
                .replace("update-ca-trust", "true");
        var process = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }

    // --- Every distro's anchors, and the host's blocklist (#2788) ---

    @Test
    void anchorsAreReadFromEveryTrustPathAndOnceEach() throws Exception {
        // Fedora's packages install a CA in /usr/share/pki/ca-trust-source/anchors/, not /etc's
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var admin = selfSigned("admin root");
        var packaged = selfSigned("packaged root");
        writeHostAnchor("admin.crt", admin);
        writeHostFile(hostDir(1, "anchors").resolve("packaged.pem"), packaged);
        writeHostFile(hostDir(1, "anchors").resolve("admin-again.crt"), admin);
        // A bundle of public roots beside anchors/ is not the host's own CAs
        writeHostFile(CertificateAuthority.hostTrustPaths.get(1).resolve("ca-bundle.crt"), selfSigned("public root"));

        assertEquals(Set.of(anchor(ca.caFingerprint()), anchor(fingerprint(parse(admin))), anchor(fingerprint(parse(packaged)))),
                CertificateAuthority.collectTrustAnchors().files().keySet());
    }

    @Test
    void debiansLocalCasAreReadWithTheirSubdirectoriesCrtAlone() throws Exception {
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var top = selfSigned("debian top");
        var nested = selfSigned("debian nested");
        var dir = CertificateAuthority.hostDebianLocalCaDir;
        writeHostFile(dir.resolve("top.crt"), top);
        writeHostFile(dir.resolve("corp/nested.crt"), nested);
        writeHostFile(dir.resolve("ignored.pem"), selfSigned("not read by update-ca-certificates"));

        assertEquals(Set.of(anchor(ca.caFingerprint()), anchor(fingerprint(parse(top))), anchor(fingerprint(parse(nested)))),
                CertificateAuthority.collectTrustAnchors().files().keySet());
    }

    @Test
    void aBlocklistedAnchorIsLeftOutAndEveryEntryIsCarried() throws Exception {
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var trusted = selfSigned("trusted root");
        var distrusted = selfSigned("distrusted root");
        var bundled = selfSigned("bundled public root");
        var legacy = selfSigned("legacy blacklisted root");
        writeHostAnchor("trusted.crt", trusted);
        writeHostAnchor("distrusted.crt", distrusted);
        // Blocklisted by another trust path, under a name p11-kit reads though it has no extension
        writeHostFile(hostDir(1, "blocklist").resolve("distrusted"), "# comment\n" + distrusted);
        writeHostFile(hostDir(0, "blocklist").resolve("bundled.pem"), bundled);
        writeHostFile(hostDir(0, "blacklist").resolve("legacy.crt"), legacy);

        var trust = CertificateAuthority.collectTrustAnchors();
        assertEquals(Set.of(anchor(ca.caFingerprint()), anchor(fingerprint(parse(trusted)))), trust.files().keySet(),
                "the host distrusts it, so instances do not trust it");
        assertEquals(Set.of(anchor(fingerprint(parse(distrusted))), anchor(fingerprint(parse(bundled))),
                anchor(fingerprint(parse(legacy)))), trust.blocklist().keySet());
        assertEquals(toPem("CERTIFICATE", parse(bundled).getEncoded()).strip(),
                trust.blocklist().get(anchor(fingerprint(parse(bundled)))));
        assertFalse(trust.blocklist().values().stream().anyMatch(pem -> pem.contains("#")), "re-encoded, not copied");
    }

    @Test
    void theIsxCaIsNeverBlocklisted() throws Exception {
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        writeHostFile(hostDir(0, "blocklist").resolve("isx.crt"), ca.caCertPem());

        var trust = CertificateAuthority.collectTrustAnchors();
        assertTrue(trust.blocklist().isEmpty(), "the proxy cannot work without it");
        assertTrue(trust.files().containsKey(anchor(ca.caFingerprint())));
        assertEquals(ca.caFingerprint(), trust.stamp());
    }

    @Test
    void aCertificateOverTheIsxCasKeyIsNeverBlocklisted() throws Exception {
        // p11-kit distrusts by key, so the certificate the CA superseded would distrust the live one
        propagateHostAnchors();
        var superseded = writeLegacyCa();
        var ca = CertificateAuthority.loadOrCreate();
        assertNotEquals(fingerprint(superseded), ca.caFingerprint(), "sanity: another certificate");
        writeHostFile(hostDir(0, "blocklist").resolve("old-isx.crt"), toPem("CERTIFICATE", superseded.getEncoded()));

        var trust = CertificateAuthority.collectTrustAnchors();
        assertTrue(trust.blocklist().isEmpty(), trust.blocklist().keySet().toString());
        assertEquals(ca.caFingerprint(), trust.stamp());
    }

    @Test
    void anAnchorOverABlocklistedKeyIsLeftOut() throws Exception {
        // The host's p11-kit distrusts every certificate over a blocklisted key, as checked on Fedora 45
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        var key = keyGen.generateKeyPair();
        var anchor = selfSigned("corp root", key);
        var blocked = selfSigned("corp root", key);
        writeHostAnchor("corp.crt", anchor);
        writeHostFile(hostDir(0, "blocklist").resolve("corp-reissued.crt"), blocked);

        var trust = CertificateAuthority.collectTrustAnchors();
        assertEquals(Set.of(anchor(ca.caFingerprint())), trust.files().keySet());
        assertEquals(Set.of(anchor(fingerprint(parse(blocked)))), trust.blocklist().keySet());
    }

    @Test
    void openSslsTrustedFormAndMixedFilesInTheBlocklistAreCarried() throws Exception {
        // p11-kit reads a TRUSTED CERTIFICATE in blocklist/ too: refusing it would keep its anchor trusted
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var trustedForm = parse(selfSigned("trusted form root"));
        var mixed = parse(selfSigned("mixed file root"));
        writeHostAnchor("trusted-form.crt", toPem("CERTIFICATE", trustedForm.getEncoded()));
        var aux = HexFormat.of().parseHex("3016301406082b0601050507030106082b06010505070302");
        writeHostFile(hostDir(0, "blocklist").resolve("trusted-form.pem"),
                toPem("TRUSTED CERTIFICATE", concat(trustedForm.getEncoded(), aux)));
        var keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        writeHostFile(hostDir(0, "blocklist").resolve("mixed.pem"),
                toPem("PUBLIC KEY", keyGen.generateKeyPair().getPublic().getEncoded()) + toPem("CERTIFICATE", mixed.getEncoded()));

        var trust = CertificateAuthority.collectTrustAnchors();
        assertEquals(Set.of(anchor(ca.caFingerprint())), trust.files().keySet(), "the host distrusts it");
        assertEquals(Set.of(anchor(fingerprint(trustedForm)), anchor(fingerprint(mixed))), trust.blocklist().keySet());
        assertEquals(toPem("CERTIFICATE", trustedForm.getEncoded()).strip(),
                trust.blocklist().get(anchor(fingerprint(trustedForm))), "written plain: a distrust carries no trust settings");
    }

    @Test
    void aBlocklistFileSaysWhatItDidNotCarry() throws Exception {
        var cert = parse(selfSigned("root"));
        var read = CertificateAuthority.blocklistCertificates(
                (toPem("PUBLIC KEY", cert.getPublicKey().getEncoded()) + toPem("CERTIFICATE", cert.getEncoded()))
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        assertEquals(List.of(cert), read.certs());
        assertNotNull(read.notCarried());
        assertNull(CertificateAuthority.blocklistCertificates(cert.getEncoded()).notCarried(), "DER");
        assertThrows(Exception.class, () -> CertificateAuthority.blocklistCertificates(
                "[p11-kit-object-v1]\nclass: certificate\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    @Test
    void aMacReadsNoLinuxTrustDirectory() {
        // On macOS the Keychain's admin domain is the one source: a Mac's /usr/local can be the user's
        assertEquals(dev.incusspawn.Platform.isMacOS(), savedTrustPaths.isEmpty());
        assertEquals(dev.incusspawn.Platform.isMacOS(), savedDebianDir == null);
    }

    @Test
    void theBlocklistIsReadOnlyWithPropagation() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        writeHostFile(hostDir(0, "blocklist").resolve("x.crt"), selfSigned("distrusted"));
        var trust = CertificateAuthority.collectTrustAnchors();
        assertTrue(trust.blocklist().isEmpty());
        assertEquals(ca.caFingerprint(), trust.stamp());
    }

    @Test
    void theStampCoversTheBlocklistAndStaysAsBeforeWithoutIt() throws Exception {
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        // Empty directories and a host with neither: the CA's fingerprint, as before
        Files.createDirectories(hostDir(0, "anchors"));
        Files.createDirectories(hostDir(0, "blocklist"));
        assertEquals(ca.caFingerprint(), CertificateAuthority.collectTrustAnchors().stamp());

        var corp = selfSigned("corp root");
        writeHostAnchor("corp.crt", corp);
        var anchorsOnly = CertificateAuthority.collectTrustAnchors();
        // The stamp a host with anchors alone was given before the blocklist was read, so it reconciles nothing
        var digest = MessageDigest.getInstance("SHA-256");
        var corpFile = anchor(fingerprint(parse(corp)));
        digest.update(corpFile.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update(anchorsOnly.files().get(corpFile).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(ca.caFingerprint() + "+" + HexFormat.of().formatHex(digest.digest()), anchorsOnly.stamp());

        writeHostFile(hostDir(0, "blocklist").resolve("other.crt"), selfSigned("distrusted"));
        var withBlocklist = CertificateAuthority.collectTrustAnchors().stamp();
        assertNotEquals(anchorsOnly.stamp(), withBlocklist, "a new blocklist entry reconciles instances");
        assertTrue(withBlocklist.startsWith(ca.caFingerprint() + "+"), withBlocklist);

        Files.delete(hostDir(0, "anchors").resolve("corp.crt"));
        assertNotEquals(ca.caFingerprint(), CertificateAuthority.collectTrustAnchors().stamp(),
                "a blocklist alone is still a host part");
    }

    @Test
    void reconcileWritesAndRemovesOnlyIsxsBlocklistEntries(@TempDir Path guest) throws Exception {
        var anchors = guest.resolve("anchors");
        var blocklist = guest.resolve("blocklist");
        Files.createDirectories(anchors);
        var stale = "isx-" + "0123456789abcdef".repeat(4) + ".crt";
        var current = "isx-" + "f".repeat(64) + ".crt";
        var ca = "isx-" + "e".repeat(64) + ".crt";
        // The blocklist directory does not exist yet: the reconcile creates it
        runReconcile(anchors, blocklist, new TreeMap<>(Map.of(ca, "CA")), new TreeMap<>(Map.of(stale, "OLD")));
        assertEquals("OLD\n", Files.readString(blocklist.resolve(stale)));

        Files.writeString(blocklist.resolve("admin.crt"), "custom");
        runReconcile(anchors, blocklist, new TreeMap<>(Map.of(ca, "CA")), new TreeMap<>(Map.of(current, "NEW")));
        assertFalse(Files.exists(blocklist.resolve(stale)), "an entry the host dropped must leave the guest");
        assertEquals("NEW\n", Files.readString(blocklist.resolve(current)));
        assertEquals("custom", Files.readString(blocklist.resolve("admin.crt")), "not isx's");

        runReconcile(anchors, blocklist, new TreeMap<>(Map.of(ca, "CA")), new TreeMap<>());
        assertFalse(Files.exists(blocklist.resolve(current)), "propagation off, or an empty blocklist, removes every entry");
        assertEquals("CA\n", Files.readString(anchors.resolve(ca)));
    }

    private static String anchor(String fingerprint) {
        return "isx-" + fingerprint + ".crt";
    }

    @Test
    void aFailedReconcileIsRetriedEvenIfTheTrustSetChangesBack() {
        // The guest's anchors were removed before the install failed: whatever the stamp says
        // now, the next check must not take it for a guest that holds a trust set. Empty means
        // "built before stamps" and is skipped, so it would never be repaired.
        CertificateAuthority.loadOrCreate();
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.CA_FINGERPRINT, "deadbeef"));
        var incus = spy(daemon.client());
        doReturn(new IncusClient.ExecResult(1, "", "update-ca-trust: failed"))
                .when(incus).shellExecWithin(eq("dev-1"), any(java.time.Duration.class), anyInt(), any(String[].class));

        var warnings = new java.util.ArrayList<String>();
        assertFalse(CertificateAuthority.fixContainerCaIfNeeded(incus, "dev-1", null, warnings::add));
        assertEquals(1, warnings.size(), "a failed revocation leaves old anchors trusted: say so");
        assertTrue(warnings.get(0).contains("update-ca-trust: failed"), warnings.get(0));

        var stamp = incus.configGet("dev-1", Metadata.CA_FINGERPRINT);
        assertFalse(stamp.isEmpty(), "an empty stamp is never checked again");
        assertNotEquals("deadbeef", stamp, "the old set's stamp would match it again");
        assertNotEquals(CertificateAuthority.collectTrustAnchors().stamp(), stamp,
                "the guest does not hold the current set");
        assertEquals(CertificateAuthority.CaStatus.CURRENT, CertificateAuthority.CaTrust.snapshot().classify(stamp),
                "the instance was being given this host's CA: branching from it is not refused");
    }

    @Test
    void concurrentReconcilesCannotKeepARemovedAnchor() throws Exception {
        // #1381: A reconciles to a set with X, B (after X is removed) to one without. Unserialized,
        // both clean before either writes, so A's X survives B's set and B stamps its set as held:
        // every later use skips the repair. A's guest exec waits until B is held off by the lock,
        // or has cleaned because nothing held it off.
        propagateHostAnchors();
        var ca = CertificateAuthority.loadOrCreate();
        var x = selfSigned("corp root x");
        var xFile = "isx-" + fingerprint(parse(x)) + ".crt";
        writeHostAnchor("x.crt", x);
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.CA_FINGERPRINT, "deadbeef"));
        var incus = spy(daemon.client());

        var guest = ConcurrentHashMap.<String>newKeySet();
        var aCleaned = new CountDownLatch(1);
        var bCleaned = new CountDownLatch(1);
        var aDone = new CountDownLatch(1);
        var a = new Thread[1];
        doAnswer(inv -> {
            var script = (String) inv.getArguments()[inv.getArguments().length - 1];
            guest.clear();
            if (Thread.currentThread() == a[0]) {
                aCleaned.countDown();
                Eventually.await("B to queue on the lock or clean", () -> bCleaned.getCount() == 0
                        || HostLockWaiter.isWaiting(CertificateAuthority.trustLockFile("dev-1")));
            } else {
                bCleaned.countDown();
                aDone.await(5, TimeUnit.SECONDS);
            }
            var written = Pattern.compile("cat > \\S*/(isx-[0-9a-f]{64}\\.crt)").matcher(script);
            while (written.find()) guest.add(written.group(1));
            return new IncusClient.ExecResult(0, "", "");
        }).when(incus).shellExecWithin(eq("dev-1"), any(java.time.Duration.class), anyInt(), any(String[].class));

        var failure = new AtomicReference<Throwable>();
        a[0] = new Thread(() -> {
            try {
                CertificateAuthority.fixContainerCaIfNeeded(incus, "dev-1", null, msg -> {});
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                aDone.countDown();
            }
        });
        a[0].start();
        assertTrue(aCleaned.await(5, TimeUnit.SECONDS), "A reached its guest exec");
        Files.delete(hostDir(0, "anchors").resolve("x.crt"));
        CertificateAuthority.fixContainerCaIfNeeded(incus, "dev-1", null, msg -> {});
        a[0].join(10_000);
        assertNull(failure.get());

        // B went last, so the instance is stamped with B's set, and holds exactly that
        var current = CertificateAuthority.collectTrustAnchors();
        assertEquals(current.stamp(), incus.configGet("dev-1", Metadata.CA_FINGERPRINT));
        assertEquals(java.util.Set.of("isx-" + ca.caFingerprint() + ".crt"), current.files().keySet());
        assertEquals(current.files().keySet(), guest,
                "an instance stamped with the current set must hold exactly it, without the removed " + xFile);
    }

    @Test
    void fixContainerCaIfNeededWarnsAndReturnsFalseWhenIncusThrows() {
        CertificateAuthority.loadOrCreate();
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.CA_FINGERPRINT, "deadbeef"));
        var incus = spy(daemon.client());
        doThrow(new IncusException("daemon unreachable\n" + "x".repeat(300)))
                .when(incus).configSet(eq("dev-1"), eq(Metadata.CA_FINGERPRINT), any());

        var warnings = new java.util.ArrayList<String>();
        assertFalse(CertificateAuthority.fixContainerCaIfNeeded(incus, "dev-1", null, warnings::add));
        assertEquals(1, warnings.size());
        assertFalse(warnings.get(0).contains("daemon unreachable"),
                "only the last line of the error is shown: " + warnings.get(0));
        assertTrue(warnings.get(0).endsWith("x".repeat(200) + "..."),
                "the line is cut at 200 characters: " + warnings.get(0));
    }

    @Test
    void aReconcileThatNeverEndsIsKilledAndRetriedOnTheNextUse() {
        // A guest whose root blocks update-ca-trust cannot hold isx shell, or isx mcp, waiting on it.
        // The client cuts the limit to 300 ms, so the test does not wait out the real one.
        CertificateAuthority.loadOrCreate();
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.CA_FINGERPRINT, "deadbeef"))
                .execHangs("update-ca-trust");
        var incus = daemon.clientWithBoundedExecsCappedAt(java.time.Duration.ofMillis(300));

        var warnings = new java.util.ArrayList<String>();
        assertFalse(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(30),
                () -> CertificateAuthority.fixContainerCaIfNeeded(incus, "dev-1", null, warnings::add)));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.get(0).endsWith("did not finish within " + CertificateAuthority.RECONCILE_LIMIT.toSeconds() + " s"),
                warnings.get(0));
        assertTrue(incus.configGet("dev-1", Metadata.CA_FINGERPRINT).endsWith("+pending"),
                "the stamp matches no set, so the next use tries again");
    }

    @Test
    void fixContainerCaIfNeededLetsAnUnexpectedFailurePropagate() {
        CertificateAuthority.loadOrCreate();
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.CA_FINGERPRINT, "deadbeef"));
        var incus = spy(daemon.client());
        doThrow(new IllegalStateException("a bug, not a retryable failure"))
                .when(incus).configSet(eq("dev-1"), eq(Metadata.CA_FINGERPRINT), any());

        var warnings = new java.util.ArrayList<String>();
        assertThrows(IllegalStateException.class,
                () -> CertificateAuthority.fixContainerCaIfNeeded(incus, "dev-1", null, warnings::add));
        assertEquals(List.of(), warnings);
    }

    @Test
    void caCertPemEncodesThisInstanceCertificate() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var expected = ca.caCertPem();
        Files.delete(tempHome.resolve(".config/incus-spawn/ca.crt"));
        assertEquals(expected, ca.caCertPem());
    }

    // --- Helpers ---

    /** Write a CA key + cert in the pre-SKI shape: basicConstraints + keyUsage only. */
    private X509Certificate writeLegacyCa() throws Exception {
        var keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        var keyPair = keyGen.generateKeyPair();
        var notBefore = new Date(System.currentTimeMillis() - 86400_000L);
        var expiry = new Date(notBefore.getTime() + 3650L * 24 * 60 * 60 * 1000);
        var serial = new BigInteger(128, new SecureRandom());
        var subject = derDistinguishedName("incus-spawn MITM CA");
        var keyUsageBits = new byte[]{0x03, 0x02, 0x01, 0x06};
        var algId = sha256WithRsaAid();

        var tbsCert = derSequence(concat(
                derExplicit(0, derInteger(BigInteger.valueOf(2))),
                derInteger(serial),
                algId,
                subject,
                derSequence(concat(derUtcTime(notBefore), derUtcTime(expiry))),
                subject,
                keyPair.getPublic().getEncoded(),
                derExplicit(3, derSequence(concat(
                        derExtension(oidBasicConstraints(), true,
                                derSequence(new byte[]{0x01, 0x01, (byte) 0xff})),
                        derExtension(oidKeyUsage(), true, keyUsageBits)
                )))
        ));
        var sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(keyPair.getPrivate());
        sig.update(tbsCert);
        var certDer = derSequence(concat(tbsCert, algId, derBitString(sig.sign())));

        var dir = SpawnConfig.configDir();
        Files.createDirectories(dir);
        var keyPath = dir.resolve("ca.key");
        Files.writeString(keyPath, toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded()));
        if (dev.incusspawn.OwnDirectory.isPosix(keyPath)) {
            Files.setPosixFilePermissions(keyPath, dev.incusspawn.OwnDirectory.OWNER_ONLY_FILE);
        }
        Files.writeString(dir.resolve("ca.crt"), toPem("CERTIFICATE", certDer));

        var cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));
        assertNull(cert.getExtensionValue(DerEncoder.SKI_OID),
                "sanity: the handcrafted legacy CA must have no SKI");
        return cert;
    }

    private static void propagateHostAnchors() throws Exception {
        Files.createDirectories(SpawnConfig.configDir());
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), "host-ca:\n  propagate: true\n");
    }

    private static void writeHostAnchor(String name, String content) throws Exception {
        writeHostFile(hostDir(0, "anchors").resolve(name), content);
    }

    private static Path hostDir(int trustPath, String dir) {
        return CertificateAuthority.hostTrustPaths.get(trustPath).resolve(dir);
    }

    private static void writeHostFile(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** A self-signed CA certificate, PEM-encoded, standing in for a corporate root. */
    private static String selfSigned(String cn) throws Exception {
        var keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        return selfSigned(cn, keyGen.generateKeyPair());
    }

    /** A self-signed CA certificate over {@code keyPair}, PEM-encoded; each call is another certificate. */
    private static String selfSigned(String cn, java.security.KeyPair keyPair) throws Exception {
        var notBefore = new Date(System.currentTimeMillis() - 86400_000L);
        var expiry = new Date(notBefore.getTime() + 3650L * 24 * 60 * 60 * 1000);
        var algId = sha256WithRsaAid();
        var subject = derDistinguishedName(cn);
        var tbsCert = derSequence(concat(
                derExplicit(0, derInteger(BigInteger.valueOf(2))),
                derInteger(new BigInteger(128, new SecureRandom())),
                algId,
                subject,
                derSequence(concat(derUtcTime(notBefore), derUtcTime(expiry))),
                subject,
                keyPair.getPublic().getEncoded(),
                derExplicit(3, derSequence(derExtension(oidBasicConstraints(), true,
                        derSequence(new byte[]{0x01, 0x01, (byte) 0xff}))))
        ));
        var sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(keyPair.getPrivate());
        sig.update(tbsCert);
        return toPem("CERTIFICATE", derSequence(concat(tbsCert, algId, derBitString(sig.sign()))));
    }

    private static X509Certificate parse(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static String fingerprint(X509Certificate cert) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    }
}
