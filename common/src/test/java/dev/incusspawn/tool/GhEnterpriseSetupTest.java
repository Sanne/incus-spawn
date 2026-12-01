package dev.incusspawn.tool;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.lifecycle.TempHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

/** The server a build names in the guest is the one the proxy serves the account's token at (#2835). */
@ExtendWith(TempHome.class)
class GhEnterpriseSetupTest {

    private static final String CONFIG = """
            github:
              token: github-real
            ghes:
              default: acme
              accounts:
                acme: { host: "GitHub.Acme.test", token: acme-real }
                hostless: { token: t }
                sneaky: { host: github.com, token: sneaky-real }
                injected: { host: "x.test; rm -rf /", token: t }
            """;

    @Test
    void theGuestNamesOnlyAHostTheProxyServes() throws Exception {
        var config = Jjq.spawnConfig(CONFIG);
        assertEquals("github.acme.test", GhEnterpriseSetup.servedHost(config, "acme"));
        assertNull(GhEnterpriseSetup.servedHost(config, "hostless"));
        assertNull(GhEnterpriseSetup.servedHost(config, "sneaky"), "github.com is the github tool's");
        assertNull(GhEnterpriseSetup.servedHost(config, "injected"), "not a host name");
        assertNull(GhEnterpriseSetup.servedHost(config, "inherit"));
        assertNull(GhEnterpriseSetup.servedHost(config, ""));
    }

    @Test
    void movingToAnotherServerIsAChangeOfWhatWasBaked() throws Exception {
        var config = Jjq.spawnConfig(CONFIG);
        var tool = new GhEnterpriseSetup();
        assertEquals("github.acme.test", tool.bakedAccountIdentity(config, null), "the default account");
        // Never blank: a blank identity is not compared, so a move to no server would not be seen
        assertEquals(dev.incusspawn.incus.Metadata.ACCOUNT_IDENTITY_NONE, tool.bakedAccountIdentity(config, "hostless"));
        assertEquals(dev.incusspawn.incus.Metadata.ACCOUNT_IDENTITY_NONE, tool.bakedAccountIdentity(config, "inherit"));
        assertEquals("", tool.bakedAccountIdentity(new dev.incusspawn.config.SpawnConfig(), null), "no account at all");
    }

    /** What decides that a build stamps no server, so an account added later is derived into its branches. */
    @Test
    void theGuestLacksTheServerOnlyWhereTheToolIsBuiltInAndNoHelperIsInstalled(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws Exception {
        var env = root.resolve("isx-env.sh");
        var gitconfig = root.resolve("gitconfig");
        var bin = java.nio.file.Files.createDirectories(root.resolve("bin"));
        var gh = bin.resolve("gh");
        java.nio.file.Files.writeString(gh, "#!/bin/sh\nexit 0\n");
        gh.toFile().setExecutable(true);
        java.util.function.Function<String, Integer> run = script -> {
            try {
                var pb = HermeticGit.configure(new ProcessBuilder("sh", "-c", script
                        .replace(dev.incusspawn.config.EnvResolver.GUEST_PATH, env.toString())
                        .replace("git config --system", "git config --file " + gitconfig)), gitconfig);
                pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
                return pb.redirectErrorStream(true).start().waitFor();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        java.nio.file.Files.writeString(env, "export GH_TOKEN=\"gho_placeholder\"\n");
        assertNotEquals(0, run.apply(GhEnterpriseSetup.LACKS_HELPER), "an instance built without the tool");
        java.nio.file.Files.writeString(env, "export GH_ENTERPRISE_TOKEN=\"gho_placeholder\"\n");
        assertEquals(0, run.apply(GhEnterpriseSetup.LACKS_HELPER), "built with the tool, no server yet");
        assertEquals(0, run.apply(GitHubGitCredential.enterpriseInstallScript("github.acme.test")));
        assertNotEquals(0, run.apply(GhEnterpriseSetup.LACKS_HELPER), "its server's helper is installed");
    }
}
