package dev.incusspawn.ssh;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.Warnings;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.HostPath;
import dev.incusspawn.util.Subprocess;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Manages a dedicated SSH key pair and per-instance SSH configuration
 * for seamless container access without passphrase prompts or host key warnings.
 */
public final class SshKeyManager {

    /** Test seam: runs between reading the managed config and writing it back. */
    static volatile Runnable afterConfigRead = () -> {};

    private static final String INCLUDE_PATH = "~/.config/incus-spawn/ssh/config";
    private static final String INCLUDE_LINE = "Include " + INCLUDE_PATH;
    private static final String CONFIG_HEADER = "# Auto-managed by incus-spawn -- do not edit\n";
    /** How long ssh-keygen may take to generate a key pair. */
    private static final java.time.Duration KEYGEN_LIMIT = java.time.Duration.ofSeconds(30);
    /** How long ssh-keygen may take to derive a public key from the private one. */
    private static final java.time.Duration DERIVE_LIMIT = java.time.Duration.ofSeconds(10);
    /** The most of ssh-keygen's output kept: a public key, or an error of a few lines. */
    private static final int KEYGEN_OUTPUT = 64 * 1024;
    private static final java.util.Set<java.nio.file.attribute.PosixFilePermission> DIR_PERMS =
            PosixFilePermissions.fromString("rwx------");
    private static final java.util.Set<java.nio.file.attribute.PosixFilePermission> PRIVATE_PERMS =
            PosixFilePermissions.fromString("rw-------");
    private SshKeyManager() {}

    public static boolean exists() {
        return Files.exists(Environment.sshKeyFile()) && Files.exists(Environment.sshPubKeyFile());
    }

    /**
     * The private key when it exists but this user cannot read it, as a {@code sudo isx} leaves it,
     * else null. {@link #exists()} counts such a pair, and instances accept its public half, but
     * ssh then fails with {@code Permission denied} (#3075). One {@code access(2)} for a key this
     * user reads, and a {@code stat} only for one it does not, to tell an unreadable key from none.
     */
    public static Path unreadableKey() {
        var key = Environment.sshKeyFile();
        return !Files.isReadable(key) && Files.exists(key) ? key : null;
    }

    /**
     * The command that makes isx's SSH files this user's again: the whole directory, since the
     * {@code sudo isx} that left the key root's may have written the Host block config and the
     * host-key pins there too, which isx then cannot write.
     */
    public static String unreadableKeyAdvice() {
        return "Run " + String.join(" && ", unreadableKeyCommands()) + " to make isx's SSH files yours again.";
    }

    /**
     * The commands of {@link #unreadableKeyAdvice()}, in order, for a frame too narrow for them
     * joined: each fits a line of its own there.
     */
    public static List<String> unreadableKeyCommands() {
        var dir = Container.shellQuote(Environment.sshDir().toString());
        var key = Container.shellQuote(Environment.sshKeyFile().toString());
        return List.of("sudo chown -R \"$USER\" " + dir, "chmod 600 " + key);
    }

    /**
     * Generate an ed25519 key pair if one does not already exist.
     */
    public static void ensureKeyPairExists() {
        if (exists()) return;

        try (var ignored = lockKeyPair()) {
            if (exists()) return;

            if (!isSshKeygenAvailable()) {
                throw new RuntimeException(
                        "ssh-keygen not found. Install openssh-clients (Fedora/RHEL) " +
                        "or openssh-client (Debian/Ubuntu) and re-run 'isx init'.");
            }
            OwnDirectory.create(Environment.sshDir());
            removeStaleStaging();

            var keyFile = Environment.sshKeyFile();
            var pubFile = Environment.sshPubKeyFile();
            // Only proof that nothing is at the key's name lets isx make a new pair: Files.exists, which
            // exists() asks, also says false for a key it cannot look at or a link whose target is missing
            if (!keyAbsent(keyFile)) {
                // ssh-keygen fails on a key it cannot read just as on a corrupt one, so an unreadable
                // key (say root's, left by a sudo isx) is kept: deleting it would cut every instance
                if (unreadableKey() != null) {
                    throw new RuntimeException("isx cannot read its SSH key " + keyFile + ". " + KEPT
                            + unreadableKeyAdvice());
                }
                requireUsable(keyFile);
                // Both are there, though exists() could not tell: the public key is a link whose target is
                // missing or out of reach (a file permissions refuse to read passes Files.exists and never
                // gets here). It is derived
                // again from the private key, as a missing one is, since nothing but that key decides what it holds
                if (!HostFile.isAbsent(pubFile)) {
                    try {
                        HostFile.requireReadable(pubFile);
                        return;
                    } catch (HostFile.Failure unusable) {
                        // derived below
                    }
                }
                // ssh-keygen refuses a key with a passphrase just as a corrupt one when it cannot ask,
                // so such a key (one a person protected) is kept, with what makes it usable
                String keyText;
                var keySeen = HostFile.look(keyFile);
                try {
                    keyText = new String(HostFile.readIfPresent(keyFile)
                            .orElseThrow(() -> HostFile.failure("read", keyFile, new java.nio.file.NoSuchFileException(keyFile.toString()))),
                            java.nio.charset.StandardCharsets.ISO_8859_1);
                } catch (HostFile.Failure e) {
                    throw new RuntimeException(e.getMessage() + " " + KEPT.strip(), e);
                }
                if (hasPassphrase(keyText)) {
                    var quoted = Container.shellQuote(keyFile.toString());
                    throw new RuntimeException("isx's SSH key " + keyFile + " has a passphrase, and isx cannot use a key with one. "
                            + KEPT + "Run ssh-keygen -p -N '' -f " + quoted + " to remove the passphrase.");
                }
                // Private key exists but public key is missing — derive it rather than
                // regenerating, because containers already have the old public key
                if (derivePublicKey()) return;
                // ssh-keygen read the key and refused it (corrupt or incompatible): the one proof that lets
                // it go, so a fresh pair can be made. Only the key that was read: one put in its place
                // since, by a person or another isx, stays
                HostFile.delete(keyFile).because("ssh-keygen read it and refused it as damaged", keySeen).ifPresent();
            }

            // As in derivePublicKey: an interrupted caller starts no ssh-keygen
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();

            // Generate into a private temporary directory inside sshDir, then move the private key
            // and finally the public key into place so concurrent readers never observe partial keys
            // and ssh-keygen never prompts to overwrite.
            // The public key isx deletes below is the one beside no private key, seen here
            var pubSeen = HostFile.look(pubFile);
            Path tmpDir = Files.createTempDirectory(Environment.sshDir(), ".keygen-");
            Path tmpKey = tmpDir.resolve("id_ed25519");
            Path tmpPub = tmpDir.resolve("id_ed25519.pub");
            try {
                Files.setPosixFilePermissions(tmpDir, DIR_PERMS);

                // Stopped, tree and all, on a timeout or an interrupt: left running, ssh-keygen could
                // still write a key pair after this one gave up
                var outcome = Subprocess.command(List.of("ssh-keygen", "-t", "ed25519",
                                "-f", tmpKey.toString(), "-N", "", "-C", "incus-spawn managed key"))
                        .timeout(KEYGEN_LIMIT).noInput().merged(KEYGEN_OUTPUT).run();
                var exited = switch (outcome) {
                    case Subprocess.Outcome.Exited e -> e;
                    case Subprocess.Outcome.Interrupted i -> {
                        Thread.interrupted(); // the exception carries it now
                        throw new InterruptedException();
                    }
                    case Subprocess.Outcome.TimedOut t -> throw new RuntimeException("ssh-keygen timed out");
                    case Subprocess.Outcome.Cancelled c -> throw new RuntimeException("ssh-keygen was cancelled");
                    case Subprocess.Outcome.FailedToStart f -> throw f.cause();
                };
                if (exited.code() != 0) {
                    throw new RuntimeException("ssh-keygen failed: " + exited.out().stdout());
                }

                // A public key without its private key belongs to no pair: it goes first, so no reader
                // sees the new private key beside it
                try {
                    HostFile.delete(pubFile).because("its private key is gone, so it belongs to no pair", pubSeen).ifPresent();
                } catch (HostFile.Failure changed) {
                    // Another isx made a pair meanwhile, which only a lock that degraded lets happen:
                    // that pair is kept and used, as when its key wins createOnce below
                    if (!HostFile.isAbsent(keyFile)) return;
                    throw changed;
                }
                // Made once and synced: the key is never put over one that appeared meanwhile, which
                // only a lock that degraded lets happen, and a power loss never leaves it empty
                if (!HostFile.at(keyFile).durable().notFollowingLinks().ownerOnly()
                        .createOnce(Files.readAllBytes(tmpKey))) {
                    // Another isx made one first: its public key is derived from it, never this one's
                    if (HostFile.isAbsent(pubFile) && !derivePublicKey()) {
                        throw new RuntimeException("Another isx made the SSH key " + keyFile
                                + " meanwhile, and ssh-keygen could not derive its public key. " + KEPT.strip());
                    }
                    return;
                }
                // Durable too: an empty public key would count as present and be handed to every instance
                HostFile.at(pubFile).durable().notFollowingLinks().readable().replace(Files.readAllBytes(tmpPub));
            } finally {
                HostFile.delete(tmpKey).madeHere().quietly();
                HostFile.delete(tmpPub).madeHere().quietly();
                HostFile.delete(tmpDir).madeHere().quietly();
            }

            // The path is for a log, not for the person setting up (#2528)
            dev.incusspawn.ClientLog.debug("SSH key pair generated at " + Environment.sshDir());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while generating SSH key pair", e);
        } catch (HostFile.Failure e) {
            throw new RuntimeException(e.getMessage(), e);
        } catch (IOException e) {
            throw new RuntimeException("Failed to generate SSH key pair: " + e.getMessage(), e);
        }
    }

    /** What every refusal to make a new pair says: why the key on disk is kept. */
    private static final String KEPT = "Every instance trusts that key, so isx keeps it rather than making a new one. ";

    /** Whether nothing is at the key's name; one isx cannot look at is named, with why it is kept. */
    private static boolean keyAbsent(Path keyFile) {
        try {
            return HostFile.isAbsent(keyFile);
        } catch (HostFile.Failure e) {
            throw new RuntimeException(e.getMessage() + " " + KEPT.strip(), e);
        }
    }

    /**
     * That ssh-keygen and ssh can read {@code file}, which is there: a link whose target is missing
     * or a file this user cannot read is named with what fixes it, and kept.
     */
    private static void requireUsable(Path file) {
        try {
            HostFile.requireReadable(file);
        } catch (HostFile.Failure e) {
            throw new RuntimeException(e.getMessage() + " " + KEPT.strip(), e);
        }
    }

    /**
     * Derive the public key from an existing private key.
     * @return true if successful
     */
    private static boolean derivePublicKey() throws InterruptedException {
        // An interrupted caller starts no ssh-keygen (#3036): Subprocess sees an interrupt only once
        // the process is started, and ssh-keygen may have answered by then, so one that came first is
        // checked here
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        // ssh-keygen refuses a private key others can read, which would read here as an unusable key
        // and replace it with one no existing instance accepts: the key is isx's own, so it is made 0600.
        // A link is left as it is, so the mode of a key a user linked in is never changed behind them,
        // and so is a key others cannot read (0400, say), which ssh-keygen accepts.
        try {
            var view = Files.getFileAttributeView(Environment.sshKeyFile(),
                    java.nio.file.attribute.PosixFileAttributeView.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            var attributes = view == null ? null : view.readAttributes();
            if (attributes != null && attributes.isRegularFile()
                    && attributes.permissions().stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))) {
                // Not followed, so a link put in its place since the read is refused rather than its target changed
                view.setPermissions(PRIVATE_PERMS);
            }
        } catch (IOException | UnsupportedOperationException e) {
            // ssh-keygen's answer decides, as before
        }
        boolean derived = false;
        try {
            // -P '': ssh-keygen never asks a terminal for a passphrase, which isx just ruled out
            // Stdout alone is the key: a warning on stderr must not end up in the public key file
            var outcome = Subprocess.command(List.of("ssh-keygen", "-y", "-P", "", "-f", Environment.sshKeyFile().toString()))
                    .timeout(DERIVE_LIMIT).noInput().capture(KEYGEN_OUTPUT, KEYGEN_OUTPUT).run();
            var exited = switch (outcome) {
                case Subprocess.Outcome.Exited e -> e;
                // An interrupt says nothing about the key: answering false would delete it
                case Subprocess.Outcome.Interrupted i -> {
                    Thread.interrupted(); // the exception carries it now
                    throw new InterruptedException();
                }
                // A slow ssh-keygen says nothing about the key either, nor one that did not start.
                // Subprocess has stopped it and waited, so a prompt it opened is gone before isx reports.
                case Subprocess.Outcome.TimedOut t ->
                        throw new IOException("ssh-keygen did not answer within " + DERIVE_LIMIT.toSeconds() + " seconds");
                case Subprocess.Outcome.Cancelled c -> throw new IOException("ssh-keygen was cancelled");
                case Subprocess.Outcome.FailedToStart f -> throw f.cause();
            };
            var pubKey = exited.out().stdout().forParsing().strip();
            // ssh-keygen says this of a passphrase hasPassphrase did not see, and of a key whose check
            // integers differ: only the person can tell which, so the key is kept for them to decide
            if (exited.code() != 0 && exited.out().stderr().contains("incorrect passphrase")) {
                var key = Environment.sshKeyFile();
                var quoted = Container.shellQuote(key.toString());
                throw new RuntimeException("isx kept its SSH key " + key
                        + ", which ssh-keygen says has a passphrase or is damaged. "
                        + "Run ssh-keygen -p -N '' -f " + quoted + " to remove a passphrase. "
                        + "For a damaged key, run rm " + quoted + " so isx makes a new pair. "
                        + "Instances made before then refuse the new key.");
            }
            // A key others can read is refused for its mode alone: one isx owns was made 0600 above, so
            // this is a linked key whose target is too open, and its mode says nothing against the key
            if (exited.code() != 0 && exited.out().stderr().contains("bad permissions")) {
                var key = Environment.sshKeyFile();
                var quoted = Container.shellQuote(key.toRealPath().toString());
                throw new RuntimeException("isx kept its SSH key " + key
                        + ", which ssh-keygen refuses because others can read it. "
                        + "Run chmod 600 " + quoted + " to let isx use it again.");
            }
            if (exited.code() != 0) return false;
            // An ssh-keygen that exited 0 read the key: no public key in what was read of its output
            // (its pipe drained too late, say) says nothing against the key, so it is kept
            if (pubKey.isEmpty()) throw new IOException("ssh-keygen read the key but printed no public key");
            derived = true;

            HostFile.at(Environment.sshPubKeyFile()).durable().notFollowingLinks().readable().replace(pubKey + "\n");
            BuildOutput.note("Wrote the SSH public key again, from its private key.");
            return true;
        } catch (InterruptedException e) {
            throw e;
        } catch (IOException e) {
            // Only ssh-keygen's answer about the key may delete it, never a failure around it
            var key = Environment.sshKeyFile();
            if (derived) {
                // ssh-keygen answered: the key is fine, and HostFile's failure says what refused the write
                throw new RuntimeException("isx kept its SSH key " + key + " but could not write its public key. "
                        + e.getMessage(), e);
            }
            var quoted = Container.shellQuote(key.toString());
            // The shell creates a redirect's file before ssh-keygen runs, and an empty .pub would count
            // as present, so the advice writes beside it and moves it into place only on success
            var pub = Container.shellQuote(Environment.sshPubKeyFile().toString());
            var tmp = Container.shellQuote(Environment.sshPubKeyFile() + ".new");
            throw new RuntimeException("isx kept its SSH key " + key
                    + " but could not derive its public key: " + e.getMessage() + ". "
                    + "Run ssh-keygen -y -f " + quoted + " > " + tmp + " && mv " + tmp + " " + pub + " || rm -f " + tmp
                    + " to write the public key yourself.", e);
        }
    }

    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN ([A-Z0-9 ]+)-----\\R(.*?)-----END \\1-----", Pattern.DOTALL);

    /**
     * Whether a private key's text says it is encrypted, in each format ssh-keygen writes: OpenSSH's
     * own (a cipher other than {@code none}), PKCS#8's {@code ENCRYPTED PRIVATE KEY}, and the
     * traditional PEM's {@code Proc-Type: 4,ENCRYPTED}. Text that is none of them answers false.
     */
    static boolean hasPassphrase(String keyText) {
        var block = PEM_BLOCK.matcher(keyText);
        if (!block.find()) return false;
        var type = block.group(1);
        var body = block.group(2);
        if (type.equals("ENCRYPTED PRIVATE KEY")) return true;
        if (!type.equals("OPENSSH PRIVATE KEY")) return body.contains("Proc-Type: 4,ENCRYPTED");
        byte[] bytes;
        try {
            bytes = java.util.Base64.getMimeDecoder().decode(body);
        } catch (IllegalArgumentException e) {
            return false;
        }
        // "openssh-key-v1\0", then the cipher name and the KDF name, each a uint32 length and its bytes
        var magic = "openssh-key-v1\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (bytes.length < magic.length
                || !java.util.Arrays.equals(bytes, 0, magic.length, magic, 0, magic.length)) return false;
        var buffer = java.nio.ByteBuffer.wrap(bytes, magic.length, bytes.length - magic.length);
        var cipher = sshString(buffer);
        var kdf = sshString(buffer);
        // A damaged cipher name alone is not a passphrase: ssh-keygen encrypts only with bcrypt's KDF,
        // so a key that names no such KDF goes on to ssh-keygen, which can still call it damaged
        return cipher != null && kdf != null && !cipher.equals("none") && kdf.equals("bcrypt");
    }

    /** The next length-prefixed string of an OpenSSH key, or null when the bytes cannot hold it. */
    private static String sshString(java.nio.ByteBuffer buffer) {
        if (buffer.remaining() < 4) return null;
        int length = buffer.getInt();
        if (length < 0 || length > buffer.remaining()) return null;
        var text = new String(buffer.array(), buffer.position(), length, java.nio.charset.StandardCharsets.US_ASCII);
        buffer.position(buffer.position() + length);
        return text;
    }

    public static String publicKeyContent() {
        var pub = Environment.sshPubKeyFile();
        try {
            return HostFile.readStringIfPresent(pub)
                    .orElseThrow(() -> HostFile.failure("read", pub, new java.nio.file.NoSuchFileException(pub.toString())))
                    .strip();
        } catch (HostFile.Failure e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    /**
     * Idempotently prepend an Include directive to ~/.ssh/config pointing
     * to the incus-spawn managed SSH config.
     *
     * @return true if the Include is present (already existed or was added), false on failure
     */
    public static boolean ensureSshConfigInclude() {
        try {
            var sshDir = Environment.home().resolve(".ssh");
            OwnDirectory.create(sshDir);
            Files.setPosixFilePermissions(sshDir, DIR_PERMS);

            var sshConfig = sshDir.resolve("config");
            // Empty only when there is no config: one isx cannot read, or a link whose target is
            // missing, is the person's and is reported, never replaced by the Include line alone
            var content = HostFile.readIfPresent(sshConfig).orElse(new byte[0]);
            // Decoded only to look for the line: the config is the person's, and is written back byte for
            // byte, so a character that is not UTF-8 is never replaced
            if (includedIn(new String(content, java.nio.charset.StandardCharsets.UTF_8))) return true;

            // Prepend Include line — must come before Host blocks to take effect. A link, as dotfiles
            // keep it, is followed, so the config is updated in place and stays a link
            var include = (INCLUDE_LINE + "\n\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            HostFile.at(sshConfig).durable().followingLinks().ownerOnly().replace(out -> {
                out.write(include);
                out.write(content);
            });
            return true;
        } catch (IOException e) {
            Warnings.warn(format("Could not add isx's Include line to ~/.ssh/config, so 'ssh <instance>' does not reach"
                    + " isx's instances: %s", lines(e.getMessage())));
            return false;
        }
    }

    private static final Pattern HOST_OR_MATCH = Pattern.compile("(?i)^(host|match)(?:[\\s=].*|$)");
    private static final Pattern KEYWORD = Pattern.compile("^([A-Za-z]+)(?:\\s*=\\s*|\\s+|$)");
    private static final Pattern INCLUDE_ARGUMENT = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)");

    /**
     * The options isx's Host block sets, in the order it writes them. ssh keeps an option's first
     * value, so one set at the top level before isx's Include would win over the block, and such a
     * config does not count as including it. {@code IdentityFile} accumulates instead, but one
     * above the Include only costs a second Include in front. A top-level {@code ProxyJump} shadows
     * the block's {@code ProxyCommand} the same way, since ssh uses whichever of the two it reads first.
     */
    static final List<String> HOST_BLOCK_OPTIONS = List.of("Hostname", "ProxyCommand", "User", "IdentityFile",
            "IdentitiesOnly", "HostKeyAlias", "HashKnownHosts", "StrictHostKeyChecking", "UserKnownHostsFile");

    /**
     * Whether {@code content} includes isx's managed config before any Host or Match block, with
     * no top-level option before it that isx's Host block sets and no Include of another file. The Include may be written in any
     * form ssh reads: its keyword in any case, after {@code =} or spaces, its path quoted or not.
     */
    static boolean includedIn(String content) {
        for (var line : content.lines().toList()) {
            var trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (HOST_OR_MATCH.matcher(trimmed).matches()) return false;
            var m = KEYWORD.matcher(trimmed);
            if (!m.find()) continue;
            var keyword = m.group(1);
            // ssh reads another Include's file here, and its options, or its Host * blocks, would win too
            if (keyword.equalsIgnoreCase("Include")) return firstIncludesManagedConfig(trimmed.substring(m.end()));
            if (keyword.equalsIgnoreCase("ProxyJump") || HOST_BLOCK_OPTIONS.stream().anyMatch(keyword::equalsIgnoreCase)) {
                return false;
            }
        }
        return false;
    }

    /**
     * Whether an Include's first argument, bare or in double or single quotes, names isx's managed config,
     * under {@code ~} or as the absolute path ssh expands it to: a file before it is read first.
     */
    private static boolean firstIncludesManagedConfig(String arguments) {
        var m = INCLUDE_ARGUMENT.matcher(arguments);
        if (!m.find()) return false;
        var path = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        return INCLUDE_PATH.equals(path) || Environment.home().resolve(INCLUDE_PATH.substring(2)).toString().equals(path);
    }

    /**
     * Whether ~/.ssh/config already includes isx's managed config, read only: so {@code ssh <name>}
     * reads an instance's Host block (#1720, the herdr integration checks it before naming one).
     */
    public static boolean hasSshConfigInclude() {
        try {
            var sshConfig = Environment.home().resolve(".ssh/config");
            // Decoded leniently, as ensureSshConfigInclude does: a config that is not UTF-8 is kept as it
            // is, so a strict decode would fail on it for good and report the Include missing
            return Files.exists(sshConfig) && includedIn(
                    new String(Files.readAllBytes(sshConfig.toRealPath()), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The managed SSH config's content, or its header alone when there is none yet; one isx cannot
     * read is thrown, never taken for none, which would drop every other instance's Host block.
     * Makes the ssh directory when it is missing.
     */
    private static String managedConfig() throws IOException {
        OwnDirectory.create(Environment.sshDir());
        return HostFile.readStringIfPresent(Environment.sshConfigFile()).orElse(CONFIG_HEADER);
    }

    /**
     * Add or replace a Host block in the managed SSH config for the given instance.
     * Uses a ProxyCommand that tunnels through the Incus exec API, so no direct
     * IP connectivity to the container is required.
     * @return true if the entry was written successfully
     */
    public static boolean addHostEntry(String instanceName) {
        return addHostEntry(instanceName, null);
    }

    /**
     * @param hostname optional address for the Hostname line, which Gateway resolves before it
     *     runs the ProxyCommand but never dials (design/instances.md "`Hostname` as a label")
     */
    public static boolean addHostEntry(String instanceName, String hostname) {
        return addHostEntry(instanceName, hostname, isxPath());
    }

    /** @param isxPath the isx a block runs, {@link #isxPath()}, resolved once by a caller that checks first */
    public static boolean addHostEntry(String instanceName, String hostname, String isxPath) {
        return writeHostBlock(instanceName, instanceName, hostname, false, isxPath);
    }

    /**
     * Set to {@code 1} in the environment of every command a host integration runs, and so of the
     * ssh it may run: {@code isx ssh-proxy --start} then starts nothing. Such a command runs from a
     * start that is preparing the instance, and would otherwise wait for that start or prepare it
     * again, as herdr's {@code machine add} through {@link #startAlias} would (#2038).
     */
    public static final String NO_START_ENV = "ISX_SSH_PROXY_NO_START";

    /** What ends the Host alias of {@link #startAlias}; no instance name holds a dot. */
    static final String START_SUFFIX = ".start.isx";

    /**
     * The SSH target that starts the instance when it is stopped, for a program that keeps a target
     * and reconnects through it, such as herdr (#2038). {@code ssh <name>} never starts one (#1720).
     */
    public static String startAlias(String instanceName) {
        return instanceName + START_SUFFIX;
    }

    /**
     * Add or replace the Host block of {@link #startAlias}: the instance's own block, but with
     * {@code isx ssh-proxy --start} and no {@code Hostname}, which only Gateway reads. Its host
     * key is the instance's, under the same {@code HostKeyAlias}. Removed with the instance's block.
     * @return true if the block is written, or already was
     */
    public static boolean addStartEntry(String instanceName) {
        return addStartEntry(instanceName, isxPath());
    }

    public static boolean addStartEntry(String instanceName, String isxPath) {
        return writeHostBlock(startAlias(instanceName), instanceName, null, true, isxPath);
    }

    /** Whether the managed SSH config has the current Host block of {@link #startAlias}. */
    public static boolean hasStartEntry(String instanceName) {
        return hasStartEntry(instanceName, isxPath());
    }

    /**
     * @param isxPath the isx a block may run: one running another isx is stale only when that isx
     *     is gone, as after isx moved (#2916)
     */
    public static boolean hasStartEntry(String instanceName, String isxPath) {
        try {
            var block = blockOf(Files.readAllLines(Environment.sshConfigFile()), startAlias(instanceName));
            return block != null && block.contains(knownHostsOption())
                    && runsIsx(block, isxPath, " ssh-proxy --start " + instanceName);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean writeHostBlock(String host, String instanceName, String hostname, boolean startIfStopped,
                                          String isxPath) {
        try (var lock = lockManagedConfig()) {
            var content = managedConfig();
            afterConfigRead.run();
            // Every other block whose isx is gone runs this one: after isx moved (a dev build swapped
            // for a package), the first block written heals the rest, running or not (#2916)
            var blocks = withIsxPath(parseWithoutHostBlocks(content, host), isxPath);

            var options = new HashMap<String, String>();
            if (hostname != null && !hostname.isEmpty()) options.put("Hostname", hostname);
            options.put("ProxyCommand", proxyCommand(isxPath, instanceName, startIfStopped));
            options.put("User", USER);
            options.put("IdentityFile", "~/.config/incus-spawn/ssh/id_ed25519");
            options.put("IdentitiesOnly", "yes");
            // The key is looked up by the instance's name, which routing goes by, never only by
            // an address isx recycles (#1863); its pin also names the address, for a client that
            // ignores the alias. Unhashed, so isx can find and replace an instance's lines.
            options.put("HostKeyAlias", instanceName);
            options.put("HashKnownHosts", "no");
            options.put("StrictHostKeyChecking", "no");
            options.put("UserKnownHostsFile", knownHostsValue());

            blocks.add("");
            blocks.add("Host " + host);
            for (var option : HOST_BLOCK_OPTIONS) {
                var value = options.get(option);
                if (value != null) blocks.add("    " + option + " " + value);
            }
            blocks.add("");

            writeIfChanged(content, String.join("\n", blocks));
            return true;
        } catch (IOException | HostLock.HostLockException e) {
            Warnings.warn(format("Could not write the SSH entry for %s, so 'ssh %s' does not reach it: %s",
                    line(host), line(host), lines(e.getMessage())));
            return false;
        }
    }

    /**
     * The block's {@code UserKnownHostsFile}: absolute, since a {@code ~} ssh expands to another
     * home than the one isx wrote would hide every pin, quoted, and with ssh's {@code %} escaped.
     */
    static String knownHostsOption() {
        return "UserKnownHostsFile " + knownHostsValue();
    }

    private static String knownHostsValue() {
        var path = Environment.sshKnownHostsFile().toAbsolutePath().toString().replace("%", "%%");
        return "\"" + path + "\"";
    }

    /**
     * Whether the managed SSH config has a current Host block for the instance, with
     * {@code hostname} as its Hostname when one is given: a block for an address the instance no
     * longer has is none, and so is one written before isx pinned host keys (#1863).
     */
    public static boolean hasHostEntry(String instanceName, String hostname) {
        return hasHostEntry(instanceName, hostname, isxPath());
    }

    /**
     * @param isxPath the isx a block may run: one running another isx is stale only when that isx
     *     is gone, as after isx moved (#2916)
     */
    public static boolean hasHostEntry(String instanceName, String hostname, String isxPath) {
        List<String> lines;
        try {
            lines = Files.readAllLines(Environment.sshConfigFile());
        } catch (IOException e) {
            // None yet, or unreadable: addHostEntry reports the latter
            return false;
        }
        return isCurrent(lines, instanceName, hostname, isxPath);
    }

    /**
     * Whether a start writes the instance's Host block: it is not current ({@link #hasHostEntry}),
     * or another block runs an isx that is gone while {@code isxPath} is there, which the write
     * points at it ({@link #withIsxPath}). So a start whose own block is current still heals the
     * blocks an isx move broke (#2916). One read of the file, and a stat per path it names.
     */
    public static boolean hostEntryNeedsWrite(String instanceName, String hostname, String isxPath) {
        List<String> lines;
        try {
            lines = Files.readAllLines(Environment.sshConfigFile());
        } catch (IOException e) {
            return true;
        }
        return !isCurrent(lines, instanceName, hostname, isxPath)
                || isRunnable(isxPath) && runsAGoneIsx(lines, isxPath);
    }

    private static boolean isCurrent(List<String> lines, String instanceName, String hostname, String isxPath) {
        var block = blockOf(lines, instanceName);
        return block != null && block.contains(knownHostsOption())
                && runsIsx(block, isxPath, " ssh-proxy " + instanceName)
                && (hostname == null || hostname.isEmpty() || block.contains("Hostname " + hostname));
    }

    /** An isx ProxyCommand line: its indent and keyword, the quoted isx path, and what follows it. */
    private static final Pattern ISX_PROXY_COMMAND = Pattern.compile("^(\\s*ProxyCommand )\"([^\"]*)\"( ssh-proxy .*)$");

    /**
     * Whether the stripped {@code block} has the ProxyCommand ending in {@code command}, running
     * {@code isxPath} or another isx that is still there. Only a gone isx makes it stale: an isx
     * whose {@code PATH} differs (a GUI app's, a service's) must not rewrite a working block (#2916).
     */
    private static boolean runsIsx(List<String> block, String isxPath, String command) {
        for (var line : block) {
            var m = ISX_PROXY_COMMAND.matcher(line);
            if (m.matches() && m.group(3).equals(command)) {
                return m.group(2).equals(isxPath) || isRunnable(m.group(2));
            }
        }
        return false;
    }

    /** Whether {@code path} is an executable file: an isx a Host block can run. */
    public static boolean isRunnable(String path) {
        var file = Path.of(path);
        return Files.isRegularFile(file) && Files.isExecutable(file);
    }

    /** Whether some isx ProxyCommand in {@code lines} runs an isx other than {@code isxPath} that is gone. */
    private static boolean runsAGoneIsx(List<String> lines, String isxPath) {
        var seen = new java.util.HashSet<String>();
        for (var line : lines) {
            var m = ISX_PROXY_COMMAND.matcher(line);
            if (m.matches() && !m.group(2).equals(isxPath) && seen.add(m.group(2)) && !isRunnable(m.group(2))) return true;
        }
        return false;
    }

    /**
     * {@code lines} with every isx ProxyCommand whose isx is gone running {@code isxPath} instead;
     * unchanged when {@code isxPath} is gone too, such as the {@code ~/.local/bin/isx} fallback of
     * an isx whose {@code PATH} does not list it, since that would swap one missing path for another.
     */
    private static List<String> withIsxPath(List<String> lines, String isxPath) {
        if (!isRunnable(isxPath)) return lines;
        var result = new ArrayList<String>(lines.size());
        for (var line : lines) {
            var m = ISX_PROXY_COMMAND.matcher(line);
            result.add(m.matches() && !m.group(2).equals(isxPath) && !isRunnable(m.group(2))
                    ? m.group(1) + "\"" + isxPath + "\"" + m.group(3) : line);
        }
        return result;
    }

    /**
     * The Host aliases of the managed SSH config whose isx is not an executable file, each with the
     * path it names: {@code ssh <alias>} fails for them (#2916). Read only, for {@code isx doctor};
     * the next block isx writes repairs them all.
     */
    public static java.util.Map<String, String> hostsWithMissingIsx() {
        var missing = new java.util.LinkedHashMap<String, String>();
        List<String> lines;
        try {
            lines = Files.readAllLines(Environment.sshConfigFile());
        } catch (IOException e) {
            return missing;
        }
        String host = null;
        for (var line : lines) {
            var trimmed = line.strip();
            if (trimmed.startsWith("Host ")) {
                host = trimmed.substring(5).strip();
                continue;
            }
            var m = ISX_PROXY_COMMAND.matcher(line);
            if (host != null && m.matches()) {
                if (!isRunnable(m.group(2))) missing.put(host, m.group(2));
            }
        }
        return missing;
    }

    /** The stripped lines of the instance's first Host block, or null when there is none. */
    private static List<String> blockOf(List<String> lines, String instanceName) {
        List<String> block = null;
        for (var line : lines) {
            var trimmed = line.strip();
            if (trimmed.startsWith("Host ")) {
                if (block != null) return block;
                if (isHostFor(trimmed, instanceName)) block = new ArrayList<>();
            } else if (block != null && !trimmed.isEmpty() && !trimmed.startsWith("#")
                    && !Character.isWhitespace(line.charAt(0))) {
                // An unindented line ends the block, as parseWithoutHostBlocks reads it
                return block;
            } else if (block != null) {
                block.add(trimmed);
            }
        }
        return block;
    }

    private static final Pattern FIELD_SEPARATOR = Pattern.compile("\\s+");
    private static final Pattern HOST_SEPARATOR = Pattern.compile(",");

    /**
     * Pin the instance's host keys in the managed {@code known_hosts} (#1863), under its name and
     * its address: the name is what its Host block's {@code HostKeyAlias} looks up, the address
     * what a client ignoring the alias dials. Replaces the instance's earlier lines where they
     * stood, and takes the address off another instance's line, whose earlier tenant it was. A
     * pin already current costs a file read and no lock.
     *
     * @param address the instance's static address, or "" for none
     * @return whether the keys are pinned; false for no keys, or a write that failed (reported)
     */
    public static boolean pinHostKeys(InstanceName instanceName, String address, List<HostKeys.HostKey> keys) {
        if (keys.isEmpty()) return false;
        var ip = normalizedAddress(address);
        var file = Environment.sshKnownHostsFile();
        try {
            var content = HostFile.readStringIfPresent(file).orElse("");
            if (pinned(content, instanceName.value(), ip, keys).equals(content)) return true;
        } catch (IOException e) {
            // Taken again under the lock, which reports it
        }
        try (var lock = lockManagedConfig()) {
            OwnDirectory.create(Environment.sshDir());
            // A known_hosts isx cannot read is reported, never taken for none: that would drop every other pin
            var content = HostFile.readStringIfPresent(file).orElse("");
            afterConfigRead.run();
            writeIfChanged(file, content, pinned(content, instanceName.value(), ip, keys));
            return true;
        } catch (IOException | HostLock.HostLockException e) {
            Warnings.warn(format("Could not record the SSH host key of %s, so ssh trusts whatever key"
                    + " %s offers when it first connects: %s", instanceName, instanceName, lines(e.getMessage())));
            return false;
        }
    }

    /** Whether the managed {@code known_hosts} holds a key for the instance's name: what herdr checks. */
    public static boolean hasHostKeys(String instanceName) {
        try {
            for (var line : Files.readAllLines(Environment.sshKnownHostsFile())) {
                var hosts = hostsOf(line);
                if (hosts != null && hosts.contains(instanceName)) return true;
            }
        } catch (IOException e) {
            // None yet, or unreadable: no pin
        }
        return false;
    }

    /** {@code content} with the instance's lines replaced by {@code keys}, at the first one's place. */
    static String pinned(String content, String instanceName, String ip, List<HostKeys.HostKey> keys) {
        var result = new ArrayList<String>();
        int at = -1;
        for (var line : content.lines().toList()) {
            var hosts = hostsOf(line);
            if (hosts == null) {
                result.add(line);
            } else if (hosts.contains(instanceName)) {
                if (at < 0) at = result.size();
            } else if (ip != null && hosts.remove(ip)) {
                // The address was another instance's before isx gave it to this one
                if (!hosts.isEmpty()) result.add(String.join(",", hosts) + " " + FIELD_SEPARATOR.split(line.strip(), 2)[1]);
            } else {
                result.add(line);
            }
        }
        var lines = keys.stream().map(key -> (ip == null ? instanceName : instanceName + "," + ip)
                + " " + key.type() + " " + key.blob() + " isx:" + instanceName).toList();
        result.addAll(at < 0 ? result.size() : at, lines);
        return String.join("\n", result) + "\n";
    }

    /** {@code content} without the instance's lines. */
    static String unpinned(String content, String instanceName) {
        var result = new ArrayList<String>();
        for (var line : content.lines().toList()) {
            var hosts = hostsOf(line);
            if (hosts == null || !hosts.contains(instanceName)) result.add(line);
        }
        return result.isEmpty() ? "" : String.join("\n", result) + "\n";
    }

    /**
     * The hosts a {@code known_hosts} line names, or null for a line that names none isx manages:
     * blank, a comment, a marker ({@code @revoked}) or a hashed host, all left as they are.
     */
    private static List<String> hostsOf(String line) {
        var trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("@") || trimmed.startsWith("|")) return null;
        var fields = FIELD_SEPARATOR.split(trimmed, 2);
        if (fields.length < 2) return null;
        return new ArrayList<>(List.of(HOST_SEPARATOR.split(fields[0])));
    }

    /** The address in dotted form, or null for none or one that is not an IPv4 address. */
    private static String normalizedAddress(String address) {
        if (address == null || address.isBlank()) return null;
        try {
            return CidrUtils.longToIp(CidrUtils.ipToLong(address.strip()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Remove the instance's Host block, and the one of its {@link #startAlias}, from the managed SSH config.
     */
    public static void removeHostEntry(InstanceName instanceName) {
        var config = Environment.sshConfigFile();
        var knownHosts = Environment.sshKnownHostsFile();
        try {
            // Neither there, which only a look that succeeded says: nothing to remove, and no lock taken
            if (HostFile.isAbsent(config) && HostFile.isAbsent(knownHosts)) return;
        } catch (HostFile.Failure e) {
            // Read again under the lock, which reports it
        }
        try (var lock = lockManagedConfig()) {
            var managed = HostFile.readStringIfPresent(config);
            if (managed.isPresent()) {
                var content = managed.get();
                afterConfigRead.run();
                var blocks = parseWithoutHostBlocks(content, instanceName.value(), startAlias(instanceName.value()));
                writeIfChanged(content, String.join("\n", blocks));
            }
            // Its pinned keys go with it: a later instance of that name has its own (#1863)
            var pins = HostFile.readStringIfPresent(knownHosts);
            if (pins.isPresent()) {
                writeIfChanged(knownHosts, pins.get(), unpinned(pins.get(), instanceName.value()));
            }
        } catch (IOException | HostLock.HostLockException e) {
            Warnings.warn(format("Could not remove %s from isx's SSH config, so 'ssh %s' still names it: %s",
                    instanceName, instanceName, lines(e.getMessage())));
        }
    }

    /**
     * Write the managed config only when it changes: destroying an instance without a Host block,
     * or re-adding the last block unchanged, leaves it alone. An earlier block moves to the end.
     */
    private static void writeIfChanged(String content, String updated) throws IOException {
        writeIfChanged(Environment.sshConfigFile(), content, updated);
    }

    private static void writeIfChanged(Path file, String content, String updated) throws IOException {
        // Removing drops the trailing newline adding writes, which is no change to ssh.
        if (!updated.stripTrailing().equals(content.stripTrailing())) {
            writeManaged(file, updated);
        }
    }

    /**
     * Clean up SSH config for a destroyed instance.
     */
    public static void cleanupInstance(InstanceName instanceName) {
        removeHostEntry(instanceName);
    }

    /**
     * Removes what a generation or a derivation that was killed left in the key directory, a
     * private key without a passphrase among it. Called under {@code .ssh-key.lock}, so no other
     * isx process is writing them, unless the lock degraded, when concurrent generations race
     * anyway. The key-generation staging is removed whatever its age: a key generated right after
     * a kill would leave the killed run's staging for good. A copy of the private key HostFile was
     * linking into place is removed only once older than {@link HostFile#STALE_COPY}, since
     * another isx's may be under way; one younger stays until a later generation finds it stale.
     * Best effort: what cannot be removed does not stop a new key being generated.
     */
    private static void removeStaleStaging() {
        try {
            // A private key HostFile was linking into place when the run was killed. Only an old one:
            // the lock may have degraded, and another isx's copy may be on its way into place now
            HostFile.removeStaleLeftovers(Environment.sshKeyFile());
        } catch (IOException e) {
            // Left for a later run, as below
        }
        List<Path> entries;
        try (var listing = Files.list(Environment.sshDir())) {
            entries = listing.toList();
        } catch (IOException e) {
            return;
        }
        for (var p : entries) {
            var name = p.getFileName().toString();
            try {
                if (name.startsWith(".keygen-") && Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    HostFile.delete(p).insideOwnDirectory().tree();
                } else if (name.startsWith(".id_ed25519.pub.") && name.endsWith(".tmp")) {
                    HostFile.delete(p).insideOwnDirectory().ifPresent();
                }
            } catch (IOException e) {
                // Left for a later run; the new key is staged in a directory of its own
            }
        }
    }

    private static HostLock lockKeyPair() {
        return HostLock.acquireOrDegrade(Environment.lockDir().resolve(".ssh-key.lock"),
                "generating the SSH key pair", waiting -> Warnings.warnNow(lines(waiting)), degraded -> Warnings.warn(lines(degraded)),
                // Outlasts a holder's ssh-keygen run (30 s) and the wait for its kill (5 s)
                java.time.Duration.ofSeconds(60));
    }

    /**
     * Held from reading the managed config to writing it back, so that two isx processes -- the
     * CLI starting one instance while the TUI clones another -- cannot each rewrite it from the
     * same old copy and silently drop the other's Host block.
     */
    private static HostLock lockManagedConfig() {
        return HostLock.acquireOrDegrade(Environment.lockDir().resolve(".ssh-config.lock"),
                "updating the SSH config", waiting -> Warnings.warnNow(lines(waiting)), degraded -> Warnings.warn(lines(degraded)));
    }

    /**
     * Parse the managed SSH config, returning all lines except those belonging to
     * the named Host block.
     */
    private static List<String> parseWithoutHostBlocks(String content, String instanceName) {
        return parseWithoutHostBlocks(content, instanceName, null);
    }

    private static List<String> parseWithoutHostBlocks(String content, String instanceName, String alsoRemove) {
        var result = new ArrayList<String>();
        var lines = content.lines().toList();
        boolean skipping = false;

        for (var line : lines) {
            var trimmed = line.strip();
            if (trimmed.startsWith("Host ")) {
                skipping = isHostFor(trimmed, instanceName)
                        || (alsoRemove != null && isHostFor(trimmed, alsoRemove));
                if (!skipping) result.add(line);
            } else if (skipping) {
                if (!trimmed.isEmpty() && !trimmed.startsWith("#") && !Character.isWhitespace(line.charAt(0))) {
                    skipping = false;
                    result.add(line);
                }
            } else {
                result.add(line);
            }
        }

        // Trim trailing empty lines
        while (!result.isEmpty() && result.get(result.size() - 1).isBlank()) {
            result.remove(result.size() - 1);
        }
        return result;
    }

    /** @param hostLine a stripped line starting with {@code "Host "} */
    private static boolean isHostFor(String hostLine, String instanceName) {
        return hostLine.substring(5).strip().equals(instanceName);
    }

    /** Who an SSH connection to an instance logs in as. */
    public static final String USER = "agentuser";

    /**
     * The ProxyCommand that reaches the instance's sshd through the Incus exec API, for a program
     * handed the connection rather than the alias, such as an orchestrator ({@code isx branch
     * --format=json}, #1720). With {@code startIfStopped} it starts a stopped instance first, as
     * {@code isx shell} would; the Host block a plain {@code ssh} reads never does.
     */
    public static String proxyCommand(String instanceName, boolean startIfStopped) {
        return proxyCommand(isxPath(), instanceName, startIfStopped);
    }

    static String proxyCommand(String isxPath, String instanceName, boolean startIfStopped) {
        return "\"" + isxPath + "\" ssh-proxy " + (startIfStopped ? "--start " : "") + instanceName;
    }

    /**
     * The isx a Host block runs: the first on the {@code PATH}, else {@code ~/.local/bin/isx}. File
     * stats only, no subprocess. Normalized and never canonical, so a Homebrew block names the
     * prefix's stable link rather than the versioned Cellar path an upgrade removes.
     */
    public static String isxPath() {
        var path = HostPath.find("isx");
        return path != null ? path : Environment.localBinIsx().toString();
    }

    private static boolean isSshKeygenAvailable() {
        return HostPath.isOnPath("ssh-keygen");
    }

    /**
     * Writes the managed SSH config or {@code known_hosts}, whole and synced: a power loss that left
     * either empty would drop every Host block or every pin, and isx writes a block again only when
     * an instance next starts. Never through a link: both are isx's own, in its own directory.
     */
    private static void writeManaged(Path target, String content) throws IOException {
        HostFile.at(target).durable().notFollowingLinks().ownerOnly().replace(content);
    }
}
