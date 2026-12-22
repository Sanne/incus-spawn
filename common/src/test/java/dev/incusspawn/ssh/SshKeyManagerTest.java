package dev.incusspawn.ssh;

import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SshKeyManagerTest {

    @TempDir
    Path tempDir;

    private String originalHome;

    @BeforeEach
    void setUp() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", originalHome);
    }

    @Test
    void existsReturnsFalseWhenNoKeys() {
        assertFalse(SshKeyManager.exists());
    }

    @Test
    void ensureKeyPairCreatesFiles() {
        SshKeyManager.ensureKeyPairExists();

        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        assertTrue(Files.exists(keyFile), "Private key should be created");
        assertTrue(Files.exists(pubFile), "Public key should be created");
        assertTrue(SshKeyManager.exists());
    }

    @Test
    void ensureKeyPairIsIdempotent() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var firstContent = Files.readString(keyFile);

        SshKeyManager.ensureKeyPairExists();
        var secondContent = Files.readString(keyFile);

        assertEquals(firstContent, secondContent, "Key should not be regenerated");
    }

    @Test
    void aPrivateKeyIsxCannotReadIsKeptAndNamedInTheError() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        var key = Files.readAllBytes(keyFile);
        Files.delete(pubFile);
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("---------"));
        try {
            // Root, or any process with CAP_DAC_OVERRIDE, reads a mode 0000 file anyway
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(keyFile));
            var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
            assertTrue(e.getMessage().contains(keyFile.toString()), e.getMessage());
            assertTrue(e.getMessage().contains("chown"), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
        }
        assertArrayEquals(key, Files.readAllBytes(keyFile), "the key every instance trusts is kept");
        assertFalse(Files.exists(pubFile));
    }

    @Test
    void aPrivateKeyWithAPassphraseIsKeptAndNamedInTheError() throws Exception {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        // A person adds a passphrase to the key every instance trusts, and the .pub goes missing
        var added = new ProcessBuilder("ssh-keygen", "-p", "-P", "", "-N", "secret", "-f", keyFile.toString())
                .redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .start();
        added.getInputStream().readAllBytes();
        assertEquals(0, added.waitFor(), "ssh-keygen -p");
        var key = Files.readAllBytes(keyFile);
        Files.delete(pubFile);

        var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
        assertTrue(e.getMessage().contains(keyFile.toString()), e.getMessage());
        // The backstop also gives ssh-keygen -p -N; only the check on the key file says this
        assertTrue(e.getMessage().contains("has a passphrase, and isx cannot use"), e.getMessage());
        assertFalse(e.getMessage().contains("damaged"), e.getMessage());
        assertTrue(e.getMessage().contains("ssh-keygen -p -N"), e.getMessage());
        assertArrayEquals(key, Files.readAllBytes(keyFile), "the key every instance trusts is kept");
        assertFalse(Files.exists(pubFile));
    }

    @Test
    void aKeyThatCannotBeReadIsNamedInTheError() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        // Readable by access(2), yet reading it fails
        Files.delete(keyFile);
        Files.createDirectory(keyFile);
        Files.delete(pubFile);

        var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
        // HostFile names the file by its directory's real path: macOS's temporary directory is a link
        var shown = keyFile.getParent().toRealPath().resolve(keyFile.getFileName());
        assertTrue(e.getMessage().startsWith("isx could not read " + shown), e.getMessage());
        assertTrue(e.getMessage().contains("isx keeps it rather than making a new one"), e.getMessage());
        assertTrue(Files.isDirectory(keyFile));
    }

    @Test
    void aKeyLinkedToAMissingTargetIsNamedAndNeverReplaced() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        var pub = Files.readString(pubFile);
        // A dotfiles checkout holds the key, and is not there yet
        var target = tempDir.resolve("dotfiles/id_ed25519");
        Files.delete(keyFile);
        Files.createSymbolicLink(keyFile, target);

        var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);

        assertTrue(e.getMessage().contains(keyFile.getParent().toRealPath().resolve(keyFile.getFileName()).toString()),
                e.getMessage());
        assertTrue(e.getMessage().contains("which does not exist"), e.getMessage());
        assertTrue(e.getMessage().contains("isx keeps it rather than making a new one"), e.getMessage());
        assertTrue(Files.isSymbolicLink(keyFile), "the link is kept");
        assertEquals(pub, Files.readString(pubFile), "the public key every instance accepts is kept");
    }

    @Test
    void aPublicKeyLinkedToAMissingTargetIsDerivedAgain() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        var key = Files.readAllBytes(keyFile);
        var pub = Files.readString(pubFile).strip();
        Files.delete(pubFile);
        Files.createSymbolicLink(pubFile, tempDir.resolve("dotfiles/id_ed25519.pub"));

        SshKeyManager.ensureKeyPairExists();

        assertArrayEquals(key, Files.readAllBytes(keyFile), "the key every instance trusts is kept");
        assertFalse(Files.isSymbolicLink(pubFile), "nothing but the private key decides what the public key holds");
        assertTrue(Files.readString(pubFile).startsWith(pub.substring(0, pub.lastIndexOf(' '))), Files.readString(pubFile));
        assertFalse(Files.exists(tempDir.resolve("dotfiles")), "nothing is written at the link's end");
    }

    @Test
    void aKeyWhoseCheckIntegersDifferIsKeptWithBothWaysOut() throws Exception {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        // ssh-keygen calls this key's refusal an incorrect passphrase, though it has none
        var lines = Files.readString(keyFile).strip().split("\n");
        var body = String.join("", Arrays.copyOfRange(lines, 1, lines.length - 1));
        var bytes = java.util.Base64.getMimeDecoder().decode(body);
        var buffer = java.nio.ByteBuffer.wrap(bytes);
        buffer.position("openssh-key-v1\0".length());
        for (int i = 0; i < 3; i++) buffer.position(buffer.position() + 4 + buffer.getInt(buffer.position()));
        buffer.getInt(); // number of keys
        buffer.position(buffer.position() + 4 + buffer.getInt(buffer.position())); // public key
        int checkInt = buffer.position() + 4; // past the private section's length
        bytes[checkInt] ^= 1;
        // The file's own first and last lines frame the key again, so no key header is written here
        Files.writeString(keyFile, lines[0] + "\n"
                + java.util.Base64.getMimeEncoder(70, "\n".getBytes()).encodeToString(bytes)
                + "\n" + lines[lines.length - 1] + "\n");
        var key = Files.readAllBytes(keyFile);
        Files.delete(pubFile);

        var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
        assertTrue(e.getMessage().contains("damaged"), e.getMessage());
        assertTrue(e.getMessage().contains("ssh-keygen -p -N"), e.getMessage());
        assertTrue(e.getMessage().contains("rm "), e.getMessage());
        assertArrayEquals(key, Files.readAllBytes(keyFile), "the key is left for the person to decide");
        assertFalse(Files.exists(pubFile));
    }

    @Test
    void keysWithAndWithoutAPassphraseAreToldApart() throws Exception {
        var dir = Files.createDirectories(tempDir.resolve("keys"));
        for (var format : List.of("RFC4716", "PEM", "PKCS8")) {
            for (var passphrase : List.of("", "secret")) {
                var key = dir.resolve(format + (passphrase.isEmpty() ? "-plain" : "-protected"));
                var made = new ProcessBuilder("ssh-keygen", "-q", "-t", "ecdsa", "-m", format,
                        "-N", passphrase, "-f", key.toString()).redirectErrorStream(true).start();
                made.getInputStream().readAllBytes();
                assertEquals(0, made.waitFor(), "ssh-keygen " + key);
                assertEquals(!passphrase.isEmpty(), SshKeyManager.hasPassphrase(Files.readString(key)), key.toString());
            }
        }
        assertFalse(SshKeyManager.hasPassphrase("not a key"));
        assertFalse(SshKeyManager.hasPassphrase("-----BEGIN OPENSSH PRIVATE KEY-----\n!!!\n-----END OPENSSH PRIVATE KEY-----\n"));
    }

    @Test
    void aPublicKeyTheUsersOwnDirectoryRefusesIsAdvisedChmodAlone() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var sshDir = tempDir.resolve(".config/incus-spawn/ssh");
        var original = Files.readString(sshDir.resolve("id_ed25519"));
        var pubFile = sshDir.resolve("id_ed25519.pub");
        Files.delete(pubFile);
        Files.setPosixFilePermissions(sshDir, PosixFilePermissions.fromString("r-x------"));
        try {
            // Root, or any process with CAP_DAC_OVERRIDE, writes in a read-only directory anyway
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(sshDir));
            var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
            // Its real path: macOS's temporary directory is a link
            assertTrue(e.getMessage().contains("Run chmod u+rwx '" + sshDir.toRealPath() + "'"), e.getMessage());
            assertFalse(e.getMessage().contains("sudo"), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(sshDir, PosixFilePermissions.fromString("rwx------"));
        }
        assertEquals(original, Files.readString(sshDir.resolve("id_ed25519")), "the key every instance trusts is kept");
    }

    @Test
    void publicKeyContentReturnsKeyData() {
        SshKeyManager.ensureKeyPairExists();
        var content = SshKeyManager.publicKeyContent();
        assertTrue(content.startsWith("ssh-ed25519 "), "Should be an ed25519 public key");
        assertTrue(content.contains("incus-spawn managed key"), "Should contain the comment");
    }

    @Test
    void addHostEntryCreatesConfigFile() {
        SshKeyManager.addHostEntry("test-instance");

        var configFile = tempDir.resolve(".config/incus-spawn/ssh/config");
        assertTrue(Files.exists(configFile));
        var content = assertDoesNotThrow(() -> Files.readString(configFile));
        assertTrue(content.contains("Host test-instance"));
        assertTrue(content.contains("ProxyCommand"));
        assertTrue(content.contains("ssh-proxy test-instance"));
        assertTrue(content.contains("User agentuser"));
        assertTrue(content.contains("IdentityFile ~/.config/incus-spawn/ssh/id_ed25519"));
        assertTrue(content.contains("IdentitiesOnly yes"));
        assertTrue(content.contains("StrictHostKeyChecking no"));
        // The key a strict client checks is found by the instance's name, in isx's pins (#1863)
        assertTrue(content.contains("    HostKeyAlias test-instance\n"), content);
        assertTrue(content.contains("    HashKnownHosts no\n"), content);
        assertTrue(content.contains("    UserKnownHostsFile \"" + knownHosts() + "\"\n"), content);
        assertFalse(content.contains("/dev/null"), content);
    }

    private Path knownHosts() {
        return tempDir.resolve(".config/incus-spawn/ssh/known_hosts").toAbsolutePath();
    }

    private static final HostKeys.HostKey ED25519 = TestHostKeys.key("ssh-ed25519", 1);
    private static final HostKeys.HostKey ECDSA = TestHostKeys.key("ecdsa-sha2-nistp256", 2);
    private static final HostKeys.HostKey OTHER = TestHostKeys.key("ssh-ed25519", 3);

    private static String pin(String name, String ip, HostKeys.HostKey key) {
        return name + (ip.isEmpty() ? "" : "," + ip) + " " + key.type() + " " + key.blob() + " isx:" + name;
    }

    @Test
    void aBlockWrittenBeforeHostKeysWerePinnedIsRewritten() throws IOException {
        // Every block isx wrote before #1863 sends the key to /dev/null: a start must replace it
        var config = tempDir.resolve(".config/incus-spawn/ssh/config");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "Host dev\n    Hostname 10.0.0.5\n    StrictHostKeyChecking no\n"
                + "    UserKnownHostsFile /dev/null\n");

        assertFalse(SshKeyManager.hasHostEntry("dev", "10.0.0.5"));
        SshKeyManager.addHostEntry("dev", "10.0.0.5");
        assertTrue(SshKeyManager.hasHostEntry("dev", "10.0.0.5"));
    }

    @Test
    void hostKeysArePinnedUnderTheNameAndTheAddress() throws IOException {
        assertTrue(SshKeyManager.pinHostKeys(InstanceName.of("dev"), "10.0.0.5", List.of(ED25519, ECDSA)));

        assertEquals(List.of(pin("dev", "10.0.0.5", ED25519), pin("dev", "10.0.0.5", ECDSA)),
                Files.readAllLines(knownHosts()));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(knownHosts())));
        assertTrue(SshKeyManager.hasHostKeys("dev"));
        assertFalse(SshKeyManager.hasHostKeys("de"));
    }

    @Test
    void withoutAnAddressTheKeyIsPinnedUnderTheNameAlone() throws IOException {
        SshKeyManager.pinHostKeys(InstanceName.of("dev"), "", List.of(ED25519));
        SshKeyManager.pinHostKeys(InstanceName.of("box"), "not-an-address", List.of(ECDSA));

        assertEquals(List.of(pin("dev", "", ED25519), pin("box", "", ECDSA)), Files.readAllLines(knownHosts()));
    }

    @Test
    void noKeysPinNothing() {
        assertFalse(SshKeyManager.pinHostKeys(InstanceName.of("dev"), "10.0.0.5", List.of()));
        assertFalse(Files.exists(knownHosts()));
        assertFalse(SshKeyManager.hasHostKeys("dev"));
    }

    @Test
    void aChangedKeyReplacesTheInstancesLinesWhereTheyStood() throws IOException {
        // In place, so two instances' starts never move each other's lines and rewrite the file
        SshKeyManager.pinHostKeys(InstanceName.of("a"), "10.0.0.1", List.of(ED25519, ECDSA));
        SshKeyManager.pinHostKeys(InstanceName.of("b"), "10.0.0.2", List.of(ED25519));

        SshKeyManager.pinHostKeys(InstanceName.of("a"), "10.0.0.1", List.of(OTHER));

        assertEquals(List.of(pin("a", "10.0.0.1", OTHER), pin("b", "10.0.0.2", ED25519)),
                Files.readAllLines(knownHosts()));
    }

    @Test
    void aCurrentPinIsNotRewritten() throws IOException {
        SshKeyManager.pinHostKeys(InstanceName.of("a"), "10.0.0.1", List.of(ED25519));
        SshKeyManager.pinHostKeys(InstanceName.of("b"), "10.0.0.2", List.of(ECDSA));
        var before = FileTime.fromMillis(0);
        Files.setLastModifiedTime(knownHosts(), before);

        assertTrue(SshKeyManager.pinHostKeys(InstanceName.of("a"), "10.0.0.1", List.of(ED25519)));

        assertEquals(before, Files.getLastModifiedTime(knownHosts()), "the pins must not be rewritten");
    }

    @Test
    void aRecycledAddressLeavesItsEarlierTenantPinnedByName() throws IOException {
        // The address is the instance's only while it holds it: a stopped instance whose address
        // went to another keeps its pin by name, and the address now names the new holder's key
        SshKeyManager.pinHostKeys(InstanceName.of("old"), "10.0.0.7", List.of(ED25519));

        SshKeyManager.pinHostKeys(InstanceName.of("new"), "10.0.0.7", List.of(OTHER));

        assertEquals(List.of(pin("old", "", ED25519), pin("new", "10.0.0.7", OTHER)),
                Files.readAllLines(knownHosts()));
    }

    @Test
    void linesIsxDoesNotManageAreLeftAsTheyAre() throws IOException {
        Files.createDirectories(knownHosts().getParent());
        var foreign = List.of("# a comment naming dev", "@revoked dev " + OTHER.type() + " " + OTHER.blob(),
                "|1|c2FsdA==|aGFzaA== " + OTHER.type() + " " + OTHER.blob(), "");
        Files.write(knownHosts(), foreign);

        SshKeyManager.pinHostKeys(InstanceName.of("dev"), "10.0.0.5", List.of(ED25519));
        SshKeyManager.cleanupInstance(InstanceName.of("dev"));

        assertEquals(foreign, Files.readAllLines(knownHosts()));
    }

    @Test
    void aLineSshAddedByTheAliasIsReplacedByThePin() throws IOException {
        // Under StrictHostKeyChecking no, ssh records a key it did not know, by the alias
        Files.createDirectories(knownHosts().getParent());
        Files.writeString(knownHosts(), "dev " + OTHER.type() + " " + OTHER.blob() + "\n");

        SshKeyManager.pinHostKeys(InstanceName.of("dev"), "10.0.0.5", List.of(ED25519));

        assertEquals(List.of(pin("dev", "10.0.0.5", ED25519)), Files.readAllLines(knownHosts()));
    }

    @Test
    void destroyingAnInstanceRemovesItsPinsOnly() throws IOException {
        SshKeyManager.addHostEntry("gone", "10.0.0.1");
        SshKeyManager.pinHostKeys(InstanceName.of("gone"), "10.0.0.1", List.of(ED25519));
        SshKeyManager.pinHostKeys(InstanceName.of("kept"), "10.0.0.2", List.of(ECDSA));

        SshKeyManager.cleanupInstance(InstanceName.of("gone"));

        assertFalse(SshKeyManager.hasHostKeys("gone"));
        assertEquals(List.of(pin("kept", "10.0.0.2", ECDSA)), Files.readAllLines(knownHosts()));
    }

    @Test
    void concurrentPinsKeepEachOthersLines() throws Exception {
        whileFirstWriterHoldsConfig(() -> SshKeyManager.pinHostKeys(InstanceName.of("first"), "10.0.0.1", List.of(ED25519)),
                () -> SshKeyManager.pinHostKeys(InstanceName.of("second"), "10.0.0.2", List.of(ECDSA)));

        assertTrue(SshKeyManager.hasHostKeys("first"));
        assertTrue(SshKeyManager.hasHostKeys("second"));
    }

    @Test
    void onlyTheProxyCommandHandedToProgramsStartsAStoppedInstance() {
        assertEquals("\"/usr/bin/isx\" ssh-proxy dev", SshKeyManager.proxyCommand("/usr/bin/isx", "dev", false));
        assertEquals("\"/usr/bin/isx\" ssh-proxy --start dev", SshKeyManager.proxyCommand("/usr/bin/isx", "dev", true));
        SshKeyManager.addHostEntry("test-instance");
        var content = assertDoesNotThrow(() -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertTrue(content.contains("ssh-proxy test-instance"), content);
        assertFalse(content.contains("--start"), "a plain ssh never starts an instance");
    }

    @Test
    void aHostnameAfterTheBlockEndsIsNotTheBlocks() throws IOException {
        // An unindented line ends a Host block, as removing one reads it: a later top-level
        // Hostname (or anything under a Match) is not this instance's address
        SshKeyManager.addHostEntry("test-instance");
        var config = tempDir.resolve(".config/incus-spawn/ssh/config");
        Files.writeString(config, Files.readString(config) + "Match all\nHostname 10.0.0.42\n");

        assertTrue(SshKeyManager.hasHostEntry("test-instance", ""));
        assertFalse(SshKeyManager.hasHostEntry("test-instance", "10.0.0.42"));

        SshKeyManager.addHostEntry("test-instance", "10.0.0.42");
        assertTrue(SshKeyManager.hasHostEntry("test-instance", "10.0.0.42"));
    }

    @Test
    void addHostEntryWithHostname() {
        SshKeyManager.addHostEntry("test-instance", "10.0.0.42");

        var content = assertDoesNotThrow(
                () -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertTrue(content.contains("Host test-instance"));
        assertTrue(content.contains("Hostname 10.0.0.42"));
        assertTrue(content.contains("ProxyCommand"));
    }

    @Test
    void addHostEntryWithNullHostnameOmitsDirective() {
        SshKeyManager.addHostEntry("test-instance", null);

        var content = assertDoesNotThrow(
                () -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertTrue(content.contains("Host test-instance"));
        assertFalse(content.contains("Hostname"));
    }

    @Test
    void addHostEntryReplacesExistingEntry() {
        SshKeyManager.addHostEntry("test-instance");
        SshKeyManager.addHostEntry("test-instance");

        var content = assertDoesNotThrow(
                () -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertEquals(1, content.lines().filter(l -> l.strip().startsWith("Host ")).count(),
                "Should have exactly one Host block");
    }

    @Test
    void addMultipleHostEntries() {
        SshKeyManager.addHostEntry("instance-a");
        SshKeyManager.addHostEntry("instance-b");

        var content = assertDoesNotThrow(
                () -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertTrue(content.contains("Host instance-a"));
        assertTrue(content.contains("Host instance-b"));
        assertEquals(2, content.lines().filter(l -> l.strip().startsWith("Host ")).count());
    }

    @Test
    void removeHostEntry() {
        SshKeyManager.addHostEntry("keep-me");
        SshKeyManager.addHostEntry("remove-me");
        SshKeyManager.removeHostEntry(InstanceName.of("remove-me"));

        var content = assertDoesNotThrow(
                () -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertTrue(content.contains("Host keep-me"));
        assertFalse(content.contains("Host remove-me"));
    }

    /**
     * The start alias (#2038) is the instance's block with {@code --start}, under the same host key
     * alias and without a Hostname; the instance's own block never starts it, and a destroy removes both.
     */
    @Test
    void theStartAliasStartsTheInstanceAndGoesWithIt() throws IOException {
        SshKeyManager.addHostEntry("keep-me", "10.0.0.4");
        SshKeyManager.addHostEntry("dev", "10.0.0.5");
        assertFalse(SshKeyManager.hasStartEntry("dev"));
        assertTrue(SshKeyManager.addStartEntry("dev"));
        assertTrue(SshKeyManager.hasStartEntry("dev"));
        assertFalse(SshKeyManager.hasStartEntry("keep-me"));
        assertEquals("dev.start.isx", SshKeyManager.startAlias("dev"));

        var config = Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config"));
        var alias = config.substring(config.indexOf("Host dev.start.isx\n"));
        alias = alias.substring(0, alias.indexOf("\n\n") < 0 ? alias.length() : alias.indexOf("\n\n"));
        assertTrue(alias.contains(" ssh-proxy --start dev\n"), alias);
        assertTrue(alias.contains("HostKeyAlias dev\n"), alias);
        assertTrue(alias.contains(SshKeyManager.knownHostsOption()), alias);
        assertFalse(alias.contains("Hostname"), alias);
        assertTrue(SshKeyManager.hasHostEntry("dev", "10.0.0.5"), "the instance's own block stays as it was");
        assertFalse(config.substring(config.indexOf("Host dev\n"), config.indexOf("Host dev.start.isx")).contains("--start"));

        SshKeyManager.addHostEntry("dev", "10.0.0.6");
        assertTrue(SshKeyManager.hasStartEntry("dev"), "a new address rewrites only the instance's block");

        SshKeyManager.removeHostEntry(InstanceName.of("dev"));
        config = Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config"));
        assertFalse(config.contains("Host dev"), config);
        assertTrue(config.contains("Host keep-me"), config);
    }

    /**
     * isx moved (a dev build in ~/.local/bin swapped for the package in /usr/bin): a block that runs
     * the old path is not current, so the next start rewrites it (#2916).
     */
    @Test
    void aBlockRunningAnIsxThatMovedIsNotCurrent() throws IOException {
        SshKeyManager.addHostEntry("dev", "10.0.0.5");
        SshKeyManager.addStartEntry("dev");
        assertTrue(SshKeyManager.hasHostEntry("dev", "10.0.0.5"));
        assertTrue(SshKeyManager.hasStartEntry("dev"));

        moveIsxInConfig("/gone/bin/isx");
        assertFalse(SshKeyManager.hasHostEntry("dev", "10.0.0.5"), "a block running an isx at another path is stale");
        assertFalse(SshKeyManager.hasStartEntry("dev"), "and so is its start alias");
    }

    /**
     * After a move, writing any one block points every other at this isx too, so the first
     * instance started heals those already running, which no start would reach (#2916).
     */
    @Test
    void writingOneBlockPointsEveryBlockAtThisIsx() throws IOException {
        runnableIsx();
        SshKeyManager.addHostEntry("running", "10.0.0.4");
        SshKeyManager.addStartEntry("running");
        SshKeyManager.addHostEntry("started", "10.0.0.5");
        moveIsxInConfig("/gone/bin/isx");

        SshKeyManager.addHostEntry("started", "10.0.0.5");

        var config = Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config"));
        assertFalse(config.contains("/gone/bin/isx"), config);
        assertTrue(SshKeyManager.hasHostEntry("running", "10.0.0.4"), config);
        assertTrue(SshKeyManager.hasStartEntry("running"), config);
        assertTrue(SshKeyManager.hasHostEntry("started", "10.0.0.5"), config);
    }

    /**
     * A block running another isx that is still there is current, and a write leaves it alone: an
     * isx started with another PATH must not rewrite working blocks to its own path (#2916).
     */
    @Test
    void aBlockRunningAnotherIsxThatIsThereIsLeftAlone() throws IOException {
        runnableIsx(); // else the write repoints nothing whatever the block runs
        var other = tempDir.resolve("other/bin/isx");
        Files.createDirectories(other.getParent());
        Files.writeString(other, "#!/bin/sh\n");
        Files.setPosixFilePermissions(other, PosixFilePermissions.fromString("rwx------"));
        SshKeyManager.addHostEntry("kept", "10.0.0.4");
        moveIsxInConfig(other.toString());
        assertTrue(SshKeyManager.hasHostEntry("kept", "10.0.0.4"));

        SshKeyManager.addHostEntry("written", "10.0.0.5");

        var config = Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config"));
        assertTrue(config.contains("\"" + other + "\" ssh-proxy kept"), config);
    }

    /**
     * A start whose own block is current still writes it while another block runs an isx that is
     * gone, so that write repoints the other: an instance branched after the move heals the rest (#2916).
     */
    @Test
    void aCurrentBlockIsWrittenAgainWhileAnotherRunsAGoneIsx() throws IOException {
        var isx = runnableIsx();
        SshKeyManager.addHostEntry("branched-since", "10.0.0.5", isx);
        SshKeyManager.addHostEntry("broken", "10.0.0.4", "/gone/bin/isx"); // as the isx that moved wrote it
        assertTrue(SshKeyManager.hasHostEntry("branched-since", "10.0.0.5", isx));

        assertTrue(SshKeyManager.hostEntryNeedsWrite("branched-since", "10.0.0.5", isx));
        SshKeyManager.addHostEntry("branched-since", "10.0.0.5", isx);

        assertTrue(SshKeyManager.hasHostEntry("broken", "10.0.0.4", isx));
        assertFalse(SshKeyManager.hostEntryNeedsWrite("branched-since", "10.0.0.5", isx), "then a start writes nothing");
    }

    /**
     * An isx that is gone itself, such as the ~/.local/bin fallback of one whose PATH lists none,
     * neither repoints the other blocks nor writes for them: it would swap one missing path for another.
     */
    @Test
    void anIsxThatIsGoneItselfRepointsNothing() throws IOException {
        var gone = "/also-gone/isx";
        SshKeyManager.addHostEntry("broken", "10.0.0.4", "/gone/bin/isx");
        SshKeyManager.addHostEntry("current", "10.0.0.5", gone);
        assertFalse(SshKeyManager.hostEntryNeedsWrite("current", "10.0.0.5", gone), "its own block is current");

        SshKeyManager.addHostEntry("current", "10.0.0.5", gone);

        var config = Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config"));
        assertTrue(config.contains("\"/gone/bin/isx\" ssh-proxy broken"), config);
    }

    /** The isx {@link SshKeyManager#isxPath()} resolves, made a runnable file when it is the missing fallback. */
    private String runnableIsx() throws IOException {
        var isx = Path.of(SshKeyManager.isxPath());
        if (!Files.exists(isx)) {
            assertTrue(isx.startsWith(tempDir), "only the fallback in the test's home is created: " + isx);
            Files.createDirectories(isx.getParent());
            Files.writeString(isx, "#!/bin/sh\n");
            Files.setPosixFilePermissions(isx, PosixFilePermissions.fromString("rwx------"));
        }
        return isx.toString();
    }

    /** isx doctor names each block whose isx is not there, and only those (#2916). */
    @Test
    void doctorFindsTheBlocksWhoseIsxIsGone() throws IOException {
        var present = tempDir.resolve("bin/isx");
        Files.createDirectories(present.getParent());
        Files.writeString(present, "#!/bin/sh\n");
        Files.setPosixFilePermissions(present, PosixFilePermissions.fromString("rwx------"));
        var config = tempDir.resolve(".config/incus-spawn/ssh/config");
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                # Auto-managed by incus-spawn -- do not edit

                Host gone
                    ProxyCommand "/gone/bin/isx" ssh-proxy gone

                Host gone.start.isx
                    ProxyCommand "/gone/bin/isx" ssh-proxy --start gone

                Host here
                    ProxyCommand "%s" ssh-proxy here
                """.formatted(present));

        assertEquals(java.util.Map.of("gone", "/gone/bin/isx", "gone.start.isx", "/gone/bin/isx"),
                SshKeyManager.hostsWithMissingIsx());
    }

    /** Every isx ProxyCommand in the managed config made to run {@code isxPath}, as an older isx at that path wrote it. */
    private void moveIsxInConfig(String isxPath) throws IOException {
        var config = tempDir.resolve(".config/incus-spawn/ssh/config");
        var moved = Files.readString(config).replace("\"" + SshKeyManager.isxPath() + "\"", "\"" + isxPath + "\"");
        Files.writeString(config, moved);
        assertTrue(moved.contains(isxPath), moved);
    }

    @Test
    void removeHostEntryNonexistent() {
        SshKeyManager.addHostEntry("keep-me");
        SshKeyManager.removeHostEntry(InstanceName.of("nonexistent"));

        var content = assertDoesNotThrow(
                () -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertTrue(content.contains("Host keep-me"));
    }

    @Test
    void ensureSshConfigIncludeCreatesConfigIfMissing() {
        assertTrue(SshKeyManager.ensureSshConfigInclude());

        var sshConfig = tempDir.resolve(".ssh/config");
        assertTrue(Files.exists(sshConfig));
        var content = assertDoesNotThrow(() -> Files.readString(sshConfig));
        assertTrue(content.contains("Include ~/.config/incus-spawn/ssh/config"));
    }

    @Test
    void ensureSshConfigIncludePrependsToExistingConfig() throws IOException {
        var sshDir = tempDir.resolve(".ssh");
        Files.createDirectories(sshDir);
        var sshConfig = sshDir.resolve("config");
        Files.writeString(sshConfig, "Host existing\n    HostName 1.2.3.4\n");

        assertTrue(SshKeyManager.ensureSshConfigInclude());

        var content = Files.readString(sshConfig);
        var lines = content.lines().toList();
        assertEquals("Include ~/.config/incus-spawn/ssh/config", lines.get(0),
                "Include should be the first line");
        assertTrue(content.contains("Host existing"), "Existing content should be preserved");
    }

    @Test
    void ensureSshConfigIncludeIsIdempotent() throws IOException {
        SshKeyManager.ensureSshConfigInclude();
        var sshConfig = tempDir.resolve(".ssh/config");
        var firstContent = Files.readString(sshConfig);

        SshKeyManager.ensureSshConfigInclude();
        var secondContent = Files.readString(sshConfig);

        assertEquals(firstContent, secondContent, "Should not duplicate the Include line");
    }

    @Test
    void fullCleanupFlow() {
        SshKeyManager.addHostEntry("my-instance");
        SshKeyManager.addHostEntry("other-instance");

        SshKeyManager.cleanupInstance(InstanceName.of("my-instance"));

        var config = assertDoesNotThrow(
                () -> Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config")));
        assertFalse(config.contains("Host my-instance"), "Host block should be removed");
        assertTrue(config.contains("Host other-instance"), "Other host should remain");
    }

    @Test
    void cleanupNonexistentInstanceIsNoOp() {
        assertDoesNotThrow(() -> SshKeyManager.cleanupInstance(InstanceName.of("nonexistent")));
    }

    @Test
    void concurrentWritersKeepEachOthersHostBlock() throws Exception {
        whileFirstWriterHoldsConfig(() -> SshKeyManager.addHostEntry("first"),
                () -> SshKeyManager.addHostEntry("second"));

        var config = Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config"));
        assertTrue(config.contains("Host first"), config);
        assertTrue(config.contains("Host second"), config);
    }

    @Test
    void concurrentRemoveKeepsAnotherWritersHostBlock() throws Exception {
        SshKeyManager.addHostEntry("gone");
        whileFirstWriterHoldsConfig(() -> SshKeyManager.removeHostEntry(InstanceName.of("gone")),
                () -> SshKeyManager.addHostEntry("kept"));

        var config = Files.readString(tempDir.resolve(".config/incus-spawn/ssh/config"));
        assertFalse(config.contains("Host gone"), config);
        assertTrue(config.contains("Host kept"), config);
    }

    /** Runs {@code second} once {@code first} has read the config, before it writes it back. */
    private static void whileFirstWriterHoldsConfig(Runnable first, Runnable second) throws Exception {
        var secondThread = new Thread(second);
        // The second writer now writes, or waits for the first one to finish
        SshKeyManager.afterConfigRead = () -> {
            SshKeyManager.afterConfigRead = () -> {};
            secondThread.start();
            try {
                dev.incusspawn.util.Eventually.await("the second writer to end or wait for the host lock",
                        () -> !secondThread.isAlive() || waitingForHostLock(secondThread));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        try {
            first.run();
            secondThread.join();
        } finally {
            SshKeyManager.afterConfigRead = () -> {};
        }
    }

    private static boolean waitingForHostLock(Thread thread) {
        var state = thread.getState();
        return (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
                && Arrays.stream(thread.getStackTrace())
                        .anyMatch(frame -> frame.getClassName().equals(HostLock.class.getName()));
    }

    @Test
    void removingAnInstanceWithoutAHostBlockLeavesTheConfigAlone() throws IOException {
        SshKeyManager.addHostEntry("with-ssh");
        var config = tempDir.resolve(".config/incus-spawn/ssh/config");
        var before = FileTime.fromMillis(0);
        Files.setLastModifiedTime(config, before);

        SshKeyManager.cleanupInstance(InstanceName.of("without-ssh"));

        assertEquals(before, Files.getLastModifiedTime(config), "the config must not be rewritten");
    }

    @Test
    void reAddingTheLastHostBlockUnchangedLeavesTheConfigAlone() throws IOException {
        SshKeyManager.addHostEntry("first", "10.0.0.1");
        SshKeyManager.addHostEntry("last", "10.0.0.2");
        var config = tempDir.resolve(".config/incus-spawn/ssh/config");
        var before = FileTime.fromMillis(0);
        Files.setLastModifiedTime(config, before);

        assertTrue(SshKeyManager.addHostEntry("last", "10.0.0.2"));

        assertEquals(before, Files.getLastModifiedTime(config), "the config must not be rewritten");
    }

    @Test
    void aHostBlockThatCannotBeWrittenIsReportedAsAWarning() throws IOException {
        // A file where the managed directory should be: the config cannot be created.
        Files.createDirectories(tempDir.resolve(".config/incus-spawn"));
        Files.writeString(tempDir.resolve(".config/incus-spawn/ssh"), "");
        var warnings = new ArrayList<String>();

        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(warnings::add))) {
            assertFalse(SshKeyManager.addHostEntry("test-instance"));
        }

        assertEquals(1, warnings.size(), "the TUI's warning log, not stderr, must get it: " + warnings);
        assertTrue(warnings.getFirst().startsWith("Could not write the SSH entry for test-instance"), warnings.getFirst());
    }

    @Test
    void anIncludeThatCannotBeWrittenIsReportedAsAWarning() throws IOException {
        // A file where ~/.ssh should be: ~/.ssh/config cannot be written.
        Files.writeString(tempDir.resolve(".ssh"), "");
        var warnings = new ArrayList<String>();

        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(warnings::add))) {
            assertFalse(SshKeyManager.ensureSshConfigInclude());
        }

        assertEquals(1, warnings.size(), "the TUI's warning log, not stderr, must get it: " + warnings);
        assertTrue(warnings.getFirst().startsWith("Could not add isx's Include line to ~/.ssh/config"), warnings.getFirst());
    }

    @Test
    void anSshConfigLinkedToAMissingTargetIsNamedAndNeverReplaced() throws IOException {
        var config = tempDir.resolve(".ssh/config");
        Files.createDirectories(config.getParent());
        Files.createSymbolicLink(config, tempDir.resolve("dotfiles/ssh_config"));
        var warnings = new ArrayList<String>();

        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(warnings::add))) {
            assertFalse(SshKeyManager.ensureSshConfigInclude());
        }

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("which does not exist"), warnings.getFirst());
        assertTrue(Files.isSymbolicLink(config), "the person's link is kept, never replaced by the Include line alone");
        assertFalse(Files.exists(tempDir.resolve("dotfiles")), "nothing is written at the link's end");
    }

    @Test
    void anSshConfigThatIsNotUtf8IsKeptByteForByte() throws IOException {
        var config = tempDir.resolve(".ssh/config");
        Files.createDirectories(config.getParent());
        // "# caf\u00e9" in Latin-1: 0xE9 alone is not UTF-8
        var original = new byte[]{'#', ' ', 'c', 'a', 'f', (byte) 0xE9, '\n', 'H', 'o', 's', 't', ' ', 'x', '\n'};
        Files.write(config, original);

        assertTrue(SshKeyManager.ensureSshConfigInclude());

        var expected = new java.io.ByteArrayOutputStream();
        expected.write("Include ~/.config/incus-spawn/ssh/config\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        expected.write(original);
        assertArrayEquals(expected.toByteArray(), Files.readAllBytes(config), "the person's bytes follow the Include line as they were");
        assertTrue(SshKeyManager.hasSshConfigInclude(), "a config kept as it was still reads as including isx's");
    }

    @Test
    void aLinkedSshConfigIsUpdatedAtItsTarget() throws IOException {
        var target = tempDir.resolve("dotfiles/ssh_config");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "Host other\n    User x\n");
        var config = tempDir.resolve(".ssh/config");
        Files.createDirectories(config.getParent());
        Files.createSymbolicLink(config, target);

        assertTrue(SshKeyManager.ensureSshConfigInclude());

        assertTrue(Files.isSymbolicLink(config), "the link is kept");
        assertTrue(Files.readString(target).startsWith("Include ~/.config/incus-spawn/ssh/config\n\nHost other\n"),
                Files.readString(target));
    }

    /** Read only: whether ~/.ssh/config includes isx's managed config before any Host block (#1720). */
    @Test
    void theIncludeIsCheckedWithoutWritingIt() throws IOException {
        var config = tempDir.resolve(".ssh/config");
        assertFalse(SshKeyManager.hasSshConfigInclude());
        assertFalse(Files.exists(config), "nothing written");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "Host other\n    User x\nInclude ~/.config/incus-spawn/ssh/config\n");
        assertFalse(SshKeyManager.hasSshConfigInclude(), "after a Host block it does not apply");
        Files.writeString(config, "Match host other\n    User x\nInclude ~/.config/incus-spawn/ssh/config\n");
        assertFalse(SshKeyManager.hasSshConfigInclude(), "after a Match block it does not apply");
        Files.writeString(config, "# mine\n\nInclude ~/.config/incus-spawn/ssh/config\n\nHost other\n");
        assertTrue(SshKeyManager.hasSshConfigInclude());

        var withOtherTopLevel = "AddKeysToAgent yes\nInclude ~/.config/incus-spawn/ssh/config\n\nHost other\n";
        Files.writeString(config, withOtherTopLevel);
        assertTrue(SshKeyManager.hasSshConfigInclude(), "an option isx's Host block does not set does not shadow it");
        assertTrue(SshKeyManager.ensureSshConfigInclude());
        assertEquals(withOtherTopLevel, Files.readString(config), "must not duplicate Include line");

        var withOtherInclude = "Include ~/.ssh/config.d/*\nInclude ~/.config/incus-spawn/ssh/config\n\nHost other\n";
        Files.writeString(config, withOtherInclude);
        assertFalse(SshKeyManager.hasSshConfigInclude(), "a file included first could set User for every host");
        assertTrue(SshKeyManager.ensureSshConfigInclude());
        assertEquals("Include ~/.config/incus-spawn/ssh/config\n\n" + withOtherInclude, Files.readString(config),
                "the Include is prepended, so isx's block comes first");
        Files.writeString(config, "Include ~/.ssh/config.d/* ~/.config/incus-spawn/ssh/config\n");
        assertFalse(SshKeyManager.hasSshConfigInclude(), "an earlier path on the same Include is read first too");

        var withGlobalUser = "User x\nInclude ~/.config/incus-spawn/ssh/config\n\nHost other\n";
        Files.writeString(config, withGlobalUser);
        assertFalse(SshKeyManager.hasSshConfigInclude(), "a global User before it would override isx's Host block");
        assertTrue(SshKeyManager.ensureSshConfigInclude());
        assertEquals("Include ~/.config/incus-spawn/ssh/config\n\n" + withGlobalUser, Files.readString(config),
                "the Include is prepended, so isx's block comes first");
        assertTrue(SshKeyManager.hasSshConfigInclude());

        Files.writeString(config, "proxycommand=nc %h %p\nInclude ~/.config/incus-spawn/ssh/config\n");
        assertFalse(SshKeyManager.hasSshConfigInclude(), "keywords match case-insensitively, with '='");
        Files.writeString(config, "ProxyJump bastion\nInclude ~/.config/incus-spawn/ssh/config\n");
        assertFalse(SshKeyManager.hasSshConfigInclude(), "a global ProxyJump would replace isx's ProxyCommand");
        Files.writeString(config, "Include " + tempDir.resolve(".config/incus-spawn/ssh/config") + "\n");
        assertTrue(SshKeyManager.hasSshConfigInclude(), "the absolute path ssh expands ~ to");

        for (var form : List.of("include ~/.config/incus-spawn/ssh/config", "Include=\"~/.config/incus-spawn/ssh/config\"",
                "Include '~/.config/incus-spawn/ssh/config'",
                "INCLUDE = ~/.config/incus-spawn/ssh/config ~/.orbstack/ssh/config")) {
            Files.writeString(config, form + "\n\nHost other\n");
            assertTrue(SshKeyManager.hasSshConfigInclude(), form);
            assertTrue(SshKeyManager.ensureSshConfigInclude());
            assertEquals(form + "\n\nHost other\n", Files.readString(config), "no second Include for " + form);
        }
    }

    @Test
    void anInterruptWhileDerivingThePublicKeyKeepsThePrivateKey() throws IOException {
        // Instances already hold the public key of this private key: deleting it on an interrupt
        // would cut every one of them off
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var original = Files.readString(keyFile);
        Files.delete(tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub"));

        Thread.currentThread().interrupt();
        try {
            var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
            assertInstanceOf(InterruptedException.class, e.getCause(), "it fails for the interrupt");
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept for the caller");
        } finally {
            Thread.interrupted();
        }
        assertEquals(original, Files.readString(keyFile), "the private key is kept");
    }

    /** ssh-keygen refuses a key others can read: that must not read as an unusable key and replace it. */
    @Test
    void aTooOpenPrivateKeyIsKeptAndItsPublicKeyDerived() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var pubFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub");
        var original = Files.readString(keyFile);
        var originalPub = Files.readString(pubFile);
        Files.delete(pubFile);
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-r--r--"));

        SshKeyManager.ensureKeyPairExists();

        assertEquals(original, Files.readString(keyFile), "the private key is kept");
        assertEquals(originalPub.strip().split(" ")[1], Files.readString(pubFile).strip().split(" ")[1], "its own public key");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(keyFile)));
    }

    @Test
    void anInterruptedCallerGeneratesNoKeyPair() {
        // waitFor would miss an interrupt once a fast ssh-keygen had exited (#3036)
        Thread.currentThread().interrupt();
        try {
            var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
            assertInstanceOf(InterruptedException.class, e.getCause(), "it fails for the interrupt");
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept for the caller");
        } finally {
            Thread.interrupted();
        }
        assertFalse(SshKeyManager.exists(), "no key pair is written");
    }

    /** A key a user linked in keeps its target's mode: isx changes only a key file of its own. */
    @Test
    void aLinkedPrivateKeyKeepsItsTargetsMode() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
        var target = tempDir.resolve("elsewhere-key");
        Files.move(keyFile, target);
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r-----"));
        Files.createSymbolicLink(keyFile, target);
        Files.delete(tempDir.resolve(".config/incus-spawn/ssh/id_ed25519.pub"));

        var original = Files.readString(target);

        // ssh-keygen refuses the group-readable target for its mode, which says nothing against the key
        var e = assertThrows(RuntimeException.class, SshKeyManager::ensureKeyPairExists);
        assertTrue(e.getMessage().contains("chmod 600"), e.getMessage());

        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
        assertTrue(Files.isSymbolicLink(keyFile), "the link is kept");
        assertEquals(original, Files.readString(keyFile), "the linked key is not replaced");
    }

    @Test
    void concurrentEnsureKeyPairExistsGeneratesOneConsistentKeyPair() throws Exception {
        int threads = 8;
        var ready = new java.util.concurrent.CountDownLatch(threads);
        var start = new java.util.concurrent.CountDownLatch(1);
        var errors = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        var pubKeys = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var workers = new ArrayList<Thread>();
        for (int i = 0; i < threads; i++) {
            var t = Thread.ofPlatform().start(() -> {
                ready.countDown();
                try {
                    start.await();
                    SshKeyManager.ensureKeyPairExists();
                    pubKeys.add(SshKeyManager.publicKeyContent());
                } catch (Throwable e) {
                    errors.add(e);
                }
            });
            workers.add(t);
        }
        assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
        start.countDown();
        for (var t : workers) {
            t.join(30_000);
            assertFalse(t.isAlive(), "every caller must return");
        }

        assertEquals(List.of(), errors, "concurrent key generation must not fail");
        assertEquals(threads, pubKeys.size());
        assertEquals(1, java.util.Set.copyOf(pubKeys).size(), "every caller must observe the same public key");
        var sshDir = tempDir.resolve(".config/incus-spawn/ssh");
        try (var listing = Files.list(sshDir)) {
            assertTrue(listing.map(p -> p.getFileName().toString())
                            .noneMatch(n -> n.startsWith(".keygen-") || n.startsWith(".id_ed25519.pub.")),
                    "no staging directory or temporary public key should be left behind");
        }
    }

    @Test
    void generationRemovesWhatAKilledGenerationLeft() throws Exception {
        var sshDir = tempDir.resolve(".config/incus-spawn/ssh");
        var staging = Files.createDirectories(sshDir.resolve(".keygen-123"));
        Files.writeString(staging.resolve("id_ed25519"), "left behind");
        Files.writeString(sshDir.resolve(".id_ed25519.pub.456.tmp"), "left behind");

        SshKeyManager.ensureKeyPairExists();

        assertTrue(SshKeyManager.exists());
        assertFalse(Files.exists(staging), "a killed generation's private key is removed");
        assertFalse(Files.exists(sshDir.resolve(".id_ed25519.pub.456.tmp")));
    }

    @Test
    void onlyAStaleCopyOfThePrivateKeyIsRemoved() throws Exception {
        var sshDir = Files.createDirectories(tempDir.resolve(".config/incus-spawn/ssh"));
        var stale = sshDir.resolve(".id_ed25519.123.tmp");
        var fresh = sshDir.resolve(".id_ed25519.456.tmp");
        Files.writeString(stale, "a killed run's key");
        Files.writeString(fresh, "another isx's key on its way into place");
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(dev.incusspawn.util.HostFile.STALE_COPY).minusSeconds(60)));

        SshKeyManager.ensureKeyPairExists();

        assertFalse(Files.exists(stale), "a crash's copy of the private key is removed");
        // The key lock may degrade, so a young copy may be another isx's write under way
        assertTrue(Files.exists(fresh), "a copy younger than HostFile.STALE_COPY is left");
    }
}
