package dev.incusspawn.tool;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.util.OutputFormat;

import java.util.List;
import java.util.Map;

/**
 * What Pi and opencode say of a Claude account that is a subscription (Pro, Max or Team). It is
 * meant for Claude Code: Anthropic bills another program's use of it as extra usage, or refuses
 * it with an error that does not say why. It can work, so it is warned about, never refused.
 */
final class ClaudeSubscription {

    private static final String NAMESPACE = SpawnConfig.ClaudeConfig.NAMESPACE;

    private ClaudeSubscription() {}

    /** The warning for the tool shown as {@code title}, or {@code null} when its account is not a subscription. */
    static ToolSetup.CredentialWarning warning(String title, SpawnConfig config, Map<String, String> selection) {
        // A pin that no longer resolves is the selection's own check to refuse, and an inherited
        // account is the parent instance's, whose type is not known here
        var name = AccountResolver.effectiveAccountOrNone(config, NAMESPACE, selection.get(NAMESPACE));
        if (name.isEmpty() || AccountResolver.INHERIT.equals(name)) return null;
        var account = config.getClaude().accountNamed(name);
        if (account == null || !account.isComplete()
                || account.effectiveType() != SpawnConfig.ClaudeAccountType.OAUTH) return null;
        return new ToolSetup.CredentialWarning(NAMESPACE,
                title + " may not work with Claude account '" + OutputFormat.oneLine(name) + "': it is a Claude subscription.",
                List.of("Anthropic bills a subscription used outside Claude Code as extra usage,"
                                + " or refuses the request with an error that does not say why.",
                        "To use an API key account instead, set 'accounts: {claude: <account>}' in the template,"
                                + " run 'isx build' on it and branch from it.",
                        "'isx account add claude' adds an account."));
    }
}
