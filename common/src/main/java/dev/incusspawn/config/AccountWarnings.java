package dev.incusspawn.config;

import dev.incusspawn.ClientLog;
import dev.incusspawn.tool.ToolSetup.CredentialWarning;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;

/**
 * Says what a tool cannot do with the account it is given, though nothing refuses it (#3211),
 * leaving out what this run has said already (#3614).
 *
 * <p>Each path to such an account asks here, and one path that leads into another hands on its
 * instance: {@code isx init} to the build it runs, a build or a branch to the credential step it
 * asks with. So no path turns the check off to avoid a repeat; it only passes on what was said.
 *
 * <p>Only advice: a failure to tell is logged, and never stops the build, branch or account change.
 */
public final class AccountWarnings {

    private final Set<CredentialWarning> said = new HashSet<>();

    /**
     * A credential step gave {@code warning} in its own words, as it saved the account. It stands
     * for that account alone: another of the namespace is still warned of.
     */
    public void alreadySaid(CredentialWarning warning) {
        said.add(warning);
    }

    /** Hands {@code how} each warning of {@code found} not said yet, with the templates it is said for. */
    public void sayOfTemplates(Callable<Map<CredentialWarning, List<String>>> found,
                               BiConsumer<CredentialWarning, List<String>> how) {
        try {
            found.call().forEach((warning, templates) -> {
                if (said.add(warning)) how.accept(warning, templates);
            });
        } catch (Exception e) {
            ClientLog.warn("Account warning check skipped: " + e);
        }
    }

    /** Warns on {@code out} of each of {@code found}, one instance's, not said yet. */
    public void sayOfInstance(Callable<? extends Collection<CredentialWarning>> found, Output out) {
        try {
            for (var warning : found.call()) {
                if (!said.add(warning)) continue;
                out.warn(TerminalText.lines(warning.message()),
                        warning.details().stream().map(TerminalText::lines).toArray(TerminalText[]::new));
            }
        } catch (Exception e) {
            ClientLog.warn("Account warning check skipped: " + e);
        }
    }
}
