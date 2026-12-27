package dev.incusspawn.lifecycle;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A branch whose template has Copilot CLI, on a GitHub account holding a classic token, is
 * warned about and still made (#3211): Git and gh take the token, Copilot CLI does not.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class BranchCopilotTokenTest {

    @BeforeEach
    void setUp() throws Exception {
        var configDir = SpawnConfig.configDir();
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("config.yaml"), """
                github:
                  accounts:
                    classic: { token: "ghp_classic" }
                    fine: { token: "github_pat_fine" }
                  default: classic
                """);
    }

    /** The warnings that name Copilot CLI, from a preflight of a full-network branch of {@code tpl-cop}. */
    private static List<String> copilotWarnings(List<String> accountOverrides) throws Exception {
        return copilotWarnings(accountOverrides, null);
    }

    private static List<String> copilotWarnings(List<String> accountOverrides,
                                                BranchFlow.MissingAccounts missingAccounts) throws Exception {
        return warnings("[copilot]", accountOverrides, missingAccounts).stream().filter(m -> m.contains("Copilot CLI")).toList();
    }

    private static List<String> warnings(String tools, List<String> accountOverrides,
                                         BranchFlow.MissingAccounts missingAccounts) throws Exception {
        return warnings(tools, accountOverrides, missingAccounts, new dev.incusspawn.config.AccountWarnings());
    }

    private static List<String> warnings(String tools, List<String> accountOverrides,
                                         BranchFlow.MissingAccounts missingAccounts,
                                         dev.incusspawn.config.AccountWarnings said) throws Exception {
        var daemon = new FakeIncusDaemon().container("tpl-cop",
                Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.PROFILE, "tpl-cop"));
        var defs = Map.of("tpl-cop", ImageDef.parseYaml("name: tpl-cop\ntools: " + tools + "\n"));
        var request = new BranchFlow.Request("tpl-cop", "cop-1", false, false, NetworkMode.FULL,
                null, null, null, null, accountOverrides, false, Map.of());
        var out = new RecordingOutput();
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        try (var ignored = BuildOutput.bind(out)) {
            BranchFlow.preflight(daemon.client(), request, defs, missingAccounts, null, null, null, said);
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }
        return out.events(RecordingOutput.Kind.WARN).stream()
                .map(RecordingOutput.Event::msg).filter(m -> m.contains(" account '")).toList();
    }

    @Test
    void aBranchOnAClassicTokenIsWarnedAbout() throws Exception {
        var warnings = copilotWarnings(List.of());
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("'classic'"), warnings.getFirst());
    }

    /** What the caller's run said already, as init's questions or the template's build did, is not said again (#3614). */
    @Test
    void whatTheCallerSaidAlreadyIsNotSaidAgain() throws Exception {
        var said = new dev.incusspawn.config.AccountWarnings();
        assertEquals(1, warnings("[copilot]", List.of(), null, said).size());
        assertEquals(List.of(), warnings("[copilot]", List.of(), null, said));
    }

    @Test
    void aBranchMovedOffTheClassicTokenIsNotWarnedAbout() throws Exception {
        assertEquals(List.of(), copilotWarnings(List.of("github=fine")));
    }

    @Test
    void aBranchMovedOntoTheClassicTokenIsWarnedAbout() throws Exception {
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), """
                github:
                  accounts:
                    classic: { token: "ghp_classic" }
                    fine: { token: "github_pat_fine" }
                  default: fine
                """);
        assertEquals(1, copilotWarnings(List.of("github=classic")).size());
    }

    /** A warning given of one classic token does not hide that of another account the branch uses. */
    @Test
    void aWarningOfOneAccountDoesNotHideThatOfAnother() throws Exception {
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), """
                github:
                  accounts:
                    old: { token: "ghp_old" }
                    given: { token: "ghp_given" }
                  default: given
                """);
        var said = new dev.incusspawn.config.AccountWarnings();
        said.alreadySaid(defaultTokenWarning());
        var warnings = warnings("[copilot]", List.of("github=old"), null, said);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("'old'"), warnings.getFirst());
    }

    /** What Copilot CLI says of the default GitHub account config.yaml holds now. */
    private static dev.incusspawn.tool.ToolSetup.CredentialWarning defaultTokenWarning() {
        return new dev.incusspawn.tool.CopilotSetup().credentialWarning(SpawnConfig.load(), Map.of(), Map.of());
    }

    /** A stand-in for the GitHub step a branch asks for its missing account: it saves a classic token. */
    private static BranchFlow.MissingAccounts givingAClassicToken(boolean stepWarned) {
        return (template, missing, said) -> {
            try {
                Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), "github:\n  token: \"ghp_given\"\n");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            if (stepWarned) said.alreadySaid(defaultTokenWarning());
            return true;
        };
    }

    /** The step that set the account up warned of its classic token: the branch does not say it again. */
    @Test
    void aClassicTokenTheAskingWarnedOfIsNotWarnedOfAgain() throws Exception {
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), "{}\n");
        assertEquals(List.of(), copilotWarnings(List.of(), givingAClassicToken(true)));
    }

    /** That step's warning is of GitHub alone: one of another account is still said. */
    @Test
    void theAskingsWarningDoesNotHideOneOfAClaudeSubscription() throws Exception {
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"),
                "claude:\n  accounts:\n    max: { type: oauth, oauthToken: \"sk-ant-oat01-x\" }\n  default: max\n");
        BranchFlow.MissingAccounts asking = (template, missing, said) -> {
            try {
                Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), "github:\n  token: \"ghp_given\"\n",
                        java.nio.file.StandardOpenOption.APPEND);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            said.alreadySaid(defaultTokenWarning());
            return true;
        };
        var warnings = warnings("[copilot, opencode]", List.of(), asking);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("Claude account 'max'"), warnings.getFirst());
    }

    @Test
    void aClassicTokenTheAskingDidNotWarnOfIsWarnedOf() throws Exception {
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), "{}\n");
        assertEquals(1, copilotWarnings(List.of(), givingAClassicToken(false)).size());
    }
}
