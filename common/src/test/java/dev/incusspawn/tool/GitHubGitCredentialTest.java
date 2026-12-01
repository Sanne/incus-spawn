package dev.incusspawn.tool;

import dev.incusspawn.incus.Container;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.ProofToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GitHubGitCredentialTest {
    @TempDir Path root;

    private Path config() { return root.resolve("gitconfig"); }
    private Path proofs() { return root.resolve("proof-tokens"); }

    private String helper() {
        return GitHubGitCredential.HELPER.replace(InstanceSecret.PROOFS_PATH, proofs().toString());
    }

    private void install() throws Exception {
        var script = GitHubGitCredential.INSTALL_SCRIPT
                .replace("git config --system", "git config --file " + Container.shellQuote(config().toString()))
                .replace(InstanceSecret.PROOFS_PATH, proofs().toString());
        assertEquals(0, run(List.of("sh", "-c", script), "", Map.of()).exit());
    }

    private String deliver(String seed) throws Exception {
        var placeholder = new ProofToken.Placeholder("GH_TOKEN", "gho_", "github");
        var profile = InstanceSecret.guestEnv(new InstanceSecret.Delivery(seed, seed), false, List.of(placeholder))
                .get(InstanceSecret.PROOFS_DELIVERY_ENV);
        Files.writeString(proofs(), profile);
        return placeholder.tokenFor(seed);
    }

    @Test
    void gitReadsTheCurrentProofWithoutALoginShellAndAfterReset() throws Exception {
        install();
        var first = deliver("11".repeat(32));
        var credential = fill("https://github.com/owner/private.git", Map.of());
        assertEquals(0, credential.exit(), credential.error());
        assertTrue(credential.output().contains("username=x-access-token\npassword=" + first + "\n"));

        var second = deliver("22".repeat(32));
        credential = fill("https://github.com/owner/private.git", Map.of("GH_TOKEN", first));
        assertEquals(0, credential.exit(), credential.error());
        assertTrue(credential.output().contains("password=" + second + "\n"));
        assertFalse(Files.readString(config()).contains(first));
        assertFalse(Files.readString(config()).contains(second));
    }

    @Test
    void installationIsIdempotentAndPreservesOtherConfiguration() throws Exception {
        Files.writeString(config(), "[user]\n name = Existing Author\n"
                + "[credential \"https://example.com\"]\n helper = other-service\n"
                + "[credential \"https://github.com\"]\n helper = !isx_github_credential_old\n helper = existing-helper\n");
        install();
        var installed = Files.readString(config());
        install();
        assertEquals(installed, Files.readString(config()));
        assertTrue(installed.contains("Existing Author"));
        assertTrue(installed.contains("other-service"));
        assertTrue(installed.contains("existing-helper"));
        var helpers = run(List.of("git", "config", "--get-all", "credential.https://github.com.helper"), "", Map.of());
        assertEquals(helper() + "\nexisting-helper\n", helpers.output());
    }

    @Test
    void noProofDoesNotInventACredential() throws Exception {
        install();
        for (var env : List.of(Map.<String, String>of(), Map.of("GH_TOKEN", "gho_placeholder"))) {
            var credential = fill("https://github.com/owner/private.git", env);
            assertNotEquals(0, credential.exit());
            assertFalse(credential.output().contains("password="));
        }
        Files.writeString(proofs(), "");
        assertNotEquals(0, fill("https://github.com/owner/private.git", Map.of()).exit());
    }

    @Test
    void theHelperIsScopedToGitHubHttpsAndDeclinesStoreAndErase() throws Exception {
        install();
        deliver("11".repeat(32));
        for (var url : List.of("http://github.com/repo", "https://example.com/repo",
                "https://api.github.com/repo", "https://github.com.evil.example/repo", "https://github.com:444/repo")) {
            assertNotEquals(0, fill(url, Map.of()).exit(), url);
        }
        // Check the helper's own guard too, even when called without Git's URL scoping.
        for (var input : List.of("protocol=http\nhost=github.com\n\n",
                "protocol=https\nhost=example.com\n\n", "protocol=https\n\n")) {
            assertEquals("", invoke("get", input).output());
        }
        var before = Files.readString(proofs());
        // The helper declines without reading; more than a pipe buffer holds made a write racing its exit fail (#1544).
        var input = "protocol=https\nhost=github.com\npassword=unused\n" + "x=y\n".repeat(32 * 1024) + "\n";
        for (var action : List.of("store", "erase")) {
            var result = invoke(action, input);
            assertEquals(0, result.exit());
            assertEquals("", result.output());
            assertEquals(before, Files.readString(proofs()));
        }
    }

    @Test
    void anExplicitTokenAndUserHelperOverrideAreRespected() throws Exception {
        install();
        deliver("11".repeat(32));
        var credential = fill("https://github.com/owner/private.git", Map.of("GH_TOKEN", "ghp_explicit-test-token"));
        assertTrue(credential.output().contains("password=ghp_explicit-test-token\n"));
        var overridden = run(List.of("git", "-c", "credential.helper=", "credential", "fill"),
                "url=https://github.com/owner/private.git\n\n", Map.of());
        assertNotEquals(0, overridden.exit(), "an explicit reset of the helper list takes precedence");
    }

    private void installEnterprise(String host) throws Exception {
        var script = GitHubGitCredential.enterpriseInstallScript(host)
                .replace("git config --system", "git config --file " + Container.shellQuote(config().toString()))
                .replace(InstanceSecret.PROOFS_PATH, proofs().toString());
        assertEquals(0, run(List.of("sh", "-c", script), "", Map.of()).exit());
    }

    private String deliverBoth(String seed) throws Exception {
        var github = new ProofToken.Placeholder("GH_TOKEN", "gho_", "github");
        var enterprise = new ProofToken.Placeholder(GhEnterpriseSetup.TOKEN_ENV, "gho_", GhEnterpriseSetup.NAMESPACE);
        var profile = InstanceSecret.guestEnv(new InstanceSecret.Delivery(seed, seed), false, List.of(github, enterprise))
                .get(InstanceSecret.PROOFS_DELIVERY_ENV);
        Files.writeString(proofs(), profile);
        return enterprise.tokenFor(seed);
    }

    @Test
    void theEnterpriseServerGetsItsOwnProofAndGitHubComKeepsItsOwn() throws Exception {
        install();
        installEnterprise("github.acme.test");
        var enterprise = deliverBoth("11".repeat(32));
        var credential = fill("https://github.acme.test/acme/proj.git", Map.of());
        assertEquals(0, credential.exit(), credential.error());
        assertTrue(credential.output().contains("password=" + enterprise + "\n"), credential.output());

        credential = fill("https://github.com/owner/private.git", Map.of());
        assertEquals(0, credential.exit(), credential.error());
        assertFalse(credential.output().contains(enterprise), "github.com never gets the enterprise proof");
        for (var url : List.of("https://ghe.other.test/repo", "http://github.acme.test/repo",
                "https://github.acme.test.evil.example/repo")) {
            assertNotEquals(0, fill(url, Map.of()).exit(), url);
        }
    }

    @Test
    void anotherServerReplacesTheEarlierOneAndNoneRemovesIt() throws Exception {
        installEnterprise("github.acme.test");
        installEnterprise("ghe.other.test");
        installEnterprise("ghe.other.test");
        deliverBoth("11".repeat(32));
        assertNotEquals(0, fill("https://github.acme.test/acme/proj.git", Map.of()).exit(),
                "the earlier server is not served once the account names another");
        assertEquals(0, fill("https://ghe.other.test/o/r.git", Map.of()).exit());
        var helpers = run(List.of("git", "config", "--get-all", "credential.https://ghe.other.test.helper"), "", Map.of());
        assertEquals(1, helpers.output().lines().count(), helpers.output());

        installEnterprise(null);
        assertFalse(Files.readString(config()).contains(GitHubGitCredential.ENTERPRISE_FUNCTION));
    }

    private Result fill(String url, Map<String, String> env) throws Exception {
        return run(List.of("git", "credential", "fill"), "url=" + url + "\n\n", env);
    }

    private Result invoke(String action, String input) throws Exception {
        return run(List.of("sh", "-c", helper().substring(1) + " " + action), input, Map.of());
    }

    private record Result(int exit, String output, String error) {}

    private Result run(List<String> command, String input, Map<String, String> env) throws Exception {
        var pb = HermeticGit.configure(new ProcessBuilder(command).directory(root.toFile()), config());
        pb.environment().putAll(env);
        // From a file, not a pipe: a helper may exit without reading, as Git allows (#1544).
        var stdin = Files.createTempFile(root, "stdin", null);
        Files.writeString(stdin, input);
        var process = pb.redirectInput(stdin.toFile()).start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            // Git runs the helper in a child shell; leave neither running after the test.
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            fail("Git must never wait for a terminal prompt");
        }
        return new Result(process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8),
                new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
    }
}
