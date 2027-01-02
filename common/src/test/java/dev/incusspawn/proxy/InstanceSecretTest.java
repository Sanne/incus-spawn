package dev.incusspawn.proxy;

import dev.incusspawn.tool.HermeticGit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The per-start instance secret (#934): what it is, how it is checked, and how the guest gets it. */
class InstanceSecretTest {

    private static final List<ProofToken.Placeholder> PLACEHOLDERS =
            List.of(new ProofToken.Placeholder("GH_TOKEN", "gho_", "github"));

    @Test
    void everySecretIsNewAndOnlyItsHashIsRecorded() {
        var first = InstanceSecret.generate();
        var second = InstanceSecret.generate();
        assertNotEquals(first, second);
        assertTrue(first.matches("[0-9a-f]{64}"), first);

        var recorded = InstanceSecret.sha256(first);
        assertNotEquals(first, recorded, "the host records a hash, never the secret");
        assertTrue(InstanceSecret.matches(first, recorded));
        assertFalse(InstanceSecret.matches(second, recorded));
    }

    @Test
    void nothingMissingEverMatches() {
        var recorded = InstanceSecret.sha256(InstanceSecret.generate());
        assertFalse(InstanceSecret.matches(null, recorded));
        assertFalse(InstanceSecret.matches("", recorded));
        assertFalse(InstanceSecret.matches(recorded, recorded), "the hash is not the secret");
        // An instance started before #934, or never by isx, has no secret: nothing passes
        assertFalse(InstanceSecret.matches(InstanceSecret.generate(), null));
        assertFalse(InstanceSecret.matches(InstanceSecret.generate(), ""));
        assertFalse(InstanceSecret.matches("", ""));
    }

    @Test
    void theGuestScriptOnlyEverCarriesASecret() {
        assertThrows(IllegalArgumentException.class, () -> InstanceSecret.guestEnv(new InstanceSecret.Delivery("x'; rm -rf / #", "00"), false, List.of()));
        assertThrows(IllegalArgumentException.class, () -> InstanceSecret.guestEnv(new InstanceSecret.Delivery("", "00"), false, List.of()));
    }

    /**
     * Runs the script against a scratch directory standing in for the guest's root. Only the
     * group differs: the guest runs it as root, which may hand the file to the instance user's
     * group, and this test is not root.
     */
    @Test
    void theGuestScriptPutsTheSecretInPlaceForTheInstanceUser(@TempDir Path root) throws Exception {
        var secret = InstanceSecret.generate();
        var gid = new String(new ProcessBuilder("id", "-g").start().getInputStream().readAllBytes()).strip();
        var script = guestScriptUnder(root, "tmpfs /run tmpfs rw,nosuid,nodev 0 0\n")
                .replace("chgrp 1000 ", "chgrp " + gid + " ");

        // Twice: it rides in probes and setup scripts that are retried until one answers
        for (int i = 0; i < 2; i++) {
            var run = run(script + "\necho \"ready${ISX_INSTANCE_SECRET}${isx_secret}${ISX_PROOF_TOKENS}${isx_proofs}${ISX_CREDENTIAL_SECRET}${isx_credential_secret}\"", secret);
            assertEquals("ready", new String(run.getInputStream().readAllBytes()).strip(),
                    "the secret does not outlive the script's own use of it");
            assertEquals(0, run.waitFor());
        }

        var file = root.resolve("run/isx/instance-secret");
        assertEquals(secret + "\n", Files.readString(file));
        assertEquals("r--r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)),
                "readable by the instance user's group, by nobody else");
        assertFalse(Files.exists(root.resolve("run/isx/instance-secret.new")));
        var proofs = root.resolve("run/isx/proof-tokens");
        assertEquals("export " + InstanceSecret.FILE_ENV_VAR + "=" + file + "\n"
                        + "export " + CredentialProof.FILE_ENV_VAR + "=" + root.resolve("run/isx/credential-secret") + "\n"
                        + "if [ -r " + proofs + " ]; then . " + proofs + "; fi\n",
                Files.readString(root.resolve("etc/profile.d/isx-instance-secret.sh")),
                "the profile names the file; the secret stays out of every process's environment");
        assertEquals(ProofToken.profile(secret, PLACEHOLDERS), Files.readString(proofs));
        assertEquals("r--r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(proofs)),
                "a proof opens a credential: the instance user's group only, like the secret");
    }

    /**
     * A login shell sources {@code isx-env.sh} first, then the secret's profile: this start's
     * proofs replace the build's static placeholders, and only the variables the build exported.
     */
    @Test
    void aLoginShellSeesThisStartsProofsInPlaceOfTheStaticPlaceholders(@TempDir Path root) throws Exception {
        var gid = new String(new ProcessBuilder("id", "-g").start().getInputStream().readAllBytes()).strip();
        var script = guestScriptUnder(root, "tmpfs /run tmpfs rw 0 0\n").replace("chgrp 1000 ", "chgrp " + gid + " ");
        var placeholders = List.of(
                new ProofToken.Placeholder("GH_TOKEN", "gho_", "github"),
                new ProofToken.Placeholder("ANTHROPIC_API_KEY", "sk-ant-", "claude"),
                new ProofToken.Placeholder("CLAUDE_CODE_OAUTH_TOKEN", "sk-ant-oat01-", "claude"));
        var envFile = root.resolve("etc/profile.d/isx-env.sh");
        Files.writeString(envFile, "export GH_TOKEN=gho_placeholder\nexport CLAUDE_CODE_OAUTH_TOKEN=sk-ant-oat01-placeholder\n");

        for (var secret : List.of(InstanceSecret.generate(), InstanceSecret.generate())) {
            var start = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
            start.environment().putAll(InstanceSecret.guestEnv(new InstanceSecret.Delivery(secret, secret), false, placeholders));
            assertEquals(0, start.start().waitFor());

            var login = new ProcessBuilder("sh", "-c", ". " + envFile + "; . " + root.resolve("etc/profile.d/isx-instance-secret.sh")
                    + "; echo \"$GH_TOKEN\"; echo \"$CLAUDE_CODE_OAUTH_TOKEN\"; echo \"${ANTHROPIC_API_KEY-unset}\"; env")
                    .redirectErrorStream(true);
            login.environment().clear();
            var lines = new String(login.start().getInputStream().readAllBytes()).lines().toList();
            assertEquals("gho_isx_" + ProofToken.derive(secret, "github"), lines.get(0));
            assertEquals("sk-ant-oat01-isx_" + ProofToken.derive(secret, "claude"), lines.get(1));
            assertEquals("unset", lines.get(2), "an OAuth-configured instance never grows an API key");
            assertTrue(lines.stream().noneMatch(l -> l.contains(secret)),
                    "the environment carries proofs, never the secret itself");
        }
    }

    @Test
    void startSuppliesTheLoginScriptToAnOlderOpenAiPiBuild(@TempDir Path root) throws Exception {
        var gid = new String(new ProcessBuilder("id", "-g").start().getInputStream().readAllBytes()).strip();
        var script = guestScriptUnder(root, "tmpfs /run tmpfs rw 0 0\n")
                .replace("/home/agentuser", root + "/home/agentuser").replace("chgrp 1000 ", "chgrp " + gid + " ");
        var agent = Files.createDirectories(root.resolve("home/agentuser/.pi/agent"));
        Files.writeString(agent.resolve("settings.json"), "{}");
        var profile = root.resolve("etc/profile.d/isx-zz-pi-chatgpt.sh");
        var env = root.resolve("etc/profile.d/isx-env.sh");
        Files.writeString(env, "export OPENAI_API_KEY=sk-placeholder\n");
        assertEquals(0, run(script, InstanceSecret.generate()).waitFor());
        assertTrue(Files.readString(profile).contains("openai-codex"));
        Files.writeString(env, "export ANTHROPIC_API_KEY=sk-ant-placeholder\n");
        assertEquals(0, run(script, InstanceSecret.generate()).waitFor());
        assertFalse(Files.exists(profile));
    }

    /** The script with its guest paths moved under {@code root}, as if {@code mounts} were the guest's. */
    static String guestScriptUnder(Path root, String mounts) throws Exception {
        Files.createDirectories(root.resolve("etc/profile.d"));
        Files.writeString(root.resolve("mounts"), mounts);
        return guestPathsUnder(InstanceSecret.GUEST_SCRIPT, root);
    }

    private static String guestPathsUnder(String script, Path root) {
        return script
                .replace("/run/isx", root + "/run/isx")
                .replace("/etc/profile.d", root + "/etc/profile.d")
                .replace("git config --system", "git config --file " + root + "/etc/gitconfig")
                .replace("/proc/mounts", root + "/mounts");
    }

    @Test
    void explicitResetInstallsTheGitHelperAndKeepsTheMcpSecret(@TempDir Path root) throws Exception {
        var gid = new String(new ProcessBuilder("id", "-g").start().getInputStream().readAllBytes()).strip();
        var secret = InstanceSecret.generate();
        var script = guestScriptUnder(root, "tmpfs /run tmpfs rw 0 0\n")
                .replace("chgrp 1000 ", "chgrp " + gid + " ");
        assertEquals(0, run(script, secret).waitFor());
        Files.delete(root.resolve("etc/gitconfig"));
        Files.writeString(root.resolve("run/isx/proof-version"), "3");

        var reset = guestPathsUnder(InstanceSecret.RESET_PROOFS_SCRIPT, root)
                .replace("chgrp 1000 ", "chgrp " + gid + " ");
        var newSeed = InstanceSecret.generate();
        assertEquals(0, run(reset, newSeed).waitFor());
        assertEquals(secret + "\n", Files.readString(root.resolve("run/isx/instance-secret")));
        assertEquals("4", Files.readString(root.resolve("run/isx/proof-version")));

        var process = HermeticGit.configure(new ProcessBuilder("git", "credential", "fill").directory(root.toFile())
                .redirectErrorStream(true), root.resolve("etc/gitconfig")).start();
        try (var stdin = process.getOutputStream()) {
            stdin.write("url=https://github.com/owner/private.git\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        var credential = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), credential);
        assertTrue(credential.contains("password=" + PLACEHOLDERS.getFirst().tokenFor(newSeed) + "\n"));
    }

    @Test
    void nothingIsWrittenBeforeRunIsMounted(@TempDir Path root) throws Exception {
        // Written then, the secret would land on the rootfs under the tmpfs, and travel in copies
        var script = guestScriptUnder(root, "/dev/sda1 / ext4 rw 0 0\n");
        // The same number of looks at the mounts, without their pauses
        var run = run(script.replace("sleep 0.05", "sleep 0") + "\necho ready", InstanceSecret.generate());
        assertEquals("ready", new String(run.getInputStream().readAllBytes()).strip());
        assertFalse(Files.exists(root.resolve("run/isx")));
        assertFalse(Files.exists(root.resolve("etc/profile.d/isx-instance-secret.sh")));
    }

    @Test
    void aGuestThatCannotTakeTheSecretStillAnswers(@TempDir Path root) throws Exception {
        // Best-effort: a box without its secret is refused by whatever checks it, but the start
        // it rides on must not hang on it
        var script = guestScriptUnder(root, "tmpfs /run tmpfs rw 0 0\n")
                .replace(root + "/run/isx", "/proc/no-such-dir/isx");
        var run = run(script + "\necho ready", InstanceSecret.generate());
        assertEquals("ready", new String(run.getInputStream().readAllBytes()).strip());
    }

    /** {@code script} run as the guest would, handed {@code secret} the way the exec hands it. */
    private static Process run(String script, String secret) throws Exception {
        var pb = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        pb.environment().putAll(InstanceSecret.guestEnv(new InstanceSecret.Delivery(secret, secret), false, PLACEHOLDERS));
        return pb.start();
    }

    /**
     * The probe a VM's shell already runs asks for a new secret when the guest holds one without
     * its proofs (#1106): given by an isx that predates them, or a delivery whose proofs write
     * failed. An empty proofs file is a delivery in which no tool declared any.
     */
    @Test
    void theGuestCheckAsksAgainForASecretWithoutItsProofs(@TempDir Path root) throws Exception {
        var check = InstanceSecret.GUEST_CHECK
                .replace("/run/isx", root + "/run/isx")
                .replace("/proc/mounts", root + "/mounts");
        Files.writeString(root.resolve("mounts"), "tmpfs /run tmpfs rw 0 0\n");
        Files.createDirectories(root.resolve("run/isx"));
        Files.writeString(root.resolve("run/isx/instance-secret"), InstanceSecret.generate() + "\n");

        assertTrue(InstanceSecret.missingIn(output(check)), "a secret with no proofs beside it");
        Files.writeString(root.resolve("run/isx/proof-tokens"), "");
        assertTrue(InstanceSecret.missingIn(output(check)), "pre-enforcement delivery needs verifier metadata");
        Files.writeString(root.resolve("run/isx/proof-version"), "3");
        Files.writeString(root.resolve("run/isx/credential-secret"), InstanceSecret.generate());
        assertTrue(InstanceSecret.missingIn(output(check)), "pre-helper deliveries need Git credential setup");
        Files.writeString(root.resolve("run/isx/proof-version"), "4");
        assertFalse(InstanceSecret.missingIn(output(check)), "an empty proofs file was still delivered");
    }

    private static String output(String script) throws Exception {
        var process = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor());
        return out;
    }
}
