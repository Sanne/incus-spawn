package dev.incusspawn.command;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.SpawnConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which templates {@code isx account add} warns about (#3211): those whose account it moved or
 * changed, never one left on an account it did not touch.
 */
class AccountAddWarningTest {

    private static SpawnConfig config(String yaml) throws Exception {
        return Jjq.spawnConfig(yaml);
    }

    private static final String CLASSIC_DEFAULT = """
            github:
              accounts:
                classic: { token: "ghp_classic" }
              default: classic
            """;

    @Test
    void addingAnotherAccountBesideAnUnchangedDefaultChangesNothing() throws Exception {
        var after = config("""
                github:
                  accounts:
                    classic: { token: "ghp_classic" }
                    bot: { token: "github_pat_bot" }
                  default: classic
                """);
        assertFalse(InitCommand.accountChanged(config(CLASSIC_DEFAULT), after, "github", null));
    }

    @Test
    void replacingTheTokenOfTheAccountChangesIt() throws Exception {
        var before = config("""
                github:
                  accounts:
                    classic: { token: "github_pat_was" }
                  default: classic
                """);
        assertTrue(InitCommand.accountChanged(before, config(CLASSIC_DEFAULT), "github", null));
    }

    @Test
    void movingTheDefaultOntoTheAccountChangesIt() throws Exception {
        var before = config("""
                github:
                  accounts:
                    classic: { token: "ghp_classic" }
                    fine: { token: "github_pat_fine" }
                  default: fine
                """);
        var after = config("""
                github:
                  accounts:
                    classic: { token: "ghp_classic" }
                    fine: { token: "github_pat_fine" }
                  default: classic
                """);
        assertTrue(InitCommand.accountChanged(before, after, "github", null));
        assertFalse(InitCommand.accountChanged(before, after, "github", "classic"), "a template pinning it did not move");
    }

    /** Adding a second account moves a flat credential into {@code accounts.default}, which changes nothing it holds. */
    @Test
    void movingAFlatCredentialIntoAccountsChangesNothing() throws Exception {
        var before = config("""
                github:
                  token: "ghp_classic"
                  host: "github.com"
                """);
        var after = config("""
                github:
                  host: "github.com"
                  accounts:
                    default: { token: "ghp_classic" }
                    bot: { token: "github_pat_bot" }
                  default: default
                """);
        assertFalse(InitCommand.accountChanged(before, after, "github", null));
    }
}
