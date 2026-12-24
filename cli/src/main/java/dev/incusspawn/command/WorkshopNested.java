package dev.incusspawn.command;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NamespaceName;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.util.TerminalText;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * {@code isx workshop --verify-builds} (#3342): the workshop runs in a VM whose template installs
 * the {@code nested-isx} tool, so the agent can build and branch a candidate template with an isx
 * and an Incus of the instance's own before it stages the file (design/templates.md "Verifying
 * builds in a nested isx").
 *
 * <p>The host gives the instance nothing it would not give another workshop: no Incus socket, no
 * mount, no build. What the mode adds is checked here before anything is asked or made, and the
 * one guest exec that points the nested isx at the outer instance's accounts.
 */
final class WorkshopNested {

    private WorkshopNested() {}

    /** The template {@code --verify-builds} offers to write and build. */
    static final String TEMPLATE = "tpl-workshop-vm";

    /** The tool that installs isx and its Incus in the instance. */
    static final String TOOL = "nested-isx";

    /** The line the guest script prints once the nested isx answers. */
    static final String READY = "nested-isx-ready";
    /** The prefix of a line naming a namespace the nested isx could not set to {@code inherit}. */
    static final String NOT_INHERITED = "nested-isx-not-inherited ";

    /** Why the mode cannot run on this host before any template is looked at, or empty. */
    static Optional<List<TerminalText>> hostRefusal(boolean macOS) {
        if (!macOS) return Optional.empty();
        return Optional.of(List.of(
                literal("--verify-builds needs a VM, which isx on macOS cannot run."),
                literal("An isx inside an instance works only in a VM for now."),
                WITHOUT));
    }

    /** What the person can do instead, said under each refusal of the host. */
    private static final TerminalText WITHOUT =
            literal("The agent still tries packages without --verify-builds.");

    /**
     * Why no built template can hold the workshop, given whether this host's Incus runs virtual
     * machines (empty when it did not say): the error, then its details.
     */
    static List<TerminalText> noTemplate(Optional<Boolean> runsVms) {
        if (runsVms.isPresent() && !runsVms.get()) {
            return List.of(literal("--verify-builds needs a VM, which this host cannot run."),
                    literal("Incus runs VMs only on a Linux host with /dev/kvm."), WITHOUT);
        }
        var lines = new ArrayList<TerminalText>();
        lines.add(format("--verify-builds needs a built VM template with %s.", line(TOOL)));
        lines.addAll(offer());
        lines.add(literal("Or name such a template with --from."));
        return lines;
    }

    /** The definition to build, with where it goes and how it is built. */
    static List<TerminalText> offer() {
        var lines = new ArrayList<TerminalText>();
        lines.add(literal("Save this as tpl-workshop-vm.yaml in"));
        lines.add(literal("~/.config/incus-spawn/images/:"));
        for (var text : definition().split("\n")) lines.add(line("  " + text));
        lines.add(literal("Then run 'isx build tpl-workshop-vm'."));
        return lines;
    }

    /** The definition the refusal offers: {@code tpl-agent} as a VM, with the nested isx. */
    static String definition() {
        return """
                name: tpl-workshop-vm
                description: isx workshop with a nested isx
                parent: tpl-agent
                type: vm
                tools:
                  - nested-isx""";
    }

    /** {@link #definition()} as isx reads it once it is written. */
    static ImageDef parsed() {
        try {
            return ImageDef.parseYaml(definition());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Why the template named with {@code --from} cannot hold this mode, or null when it can. */
    static TerminalText unfit(String template, WorkshopLaunch.Built built) {
        if (!built.vm()) {
            return format("template '%s' is not a VM, which --verify-builds needs.", line(template));
        }
        if (!built.tools().contains(TOOL)) {
            return format("template '%s' does not install %s.", line(template), line(TOOL));
        }
        return null;
    }

    /** Whether {@code built} can hold this mode, its agent aside. */
    static boolean fits(WorkshopLaunch.Built built) {
        return built.vm() && built.tools().contains(TOOL);
    }

    /**
     * The namespaces the nested isx inherits: each one the host has an account for. The outer
     * instance gets a proof for each of them, so an inner instance on {@code inherit} uses the
     * workshop's own account; a namespace the host has none for has nothing to inherit.
     */
    static List<String> inheritedNamespaces(SpawnConfig config) {
        var namespaces = new ArrayList<String>();
        for (var ns : AccountSelection.namespaceSetups(config).keySet()) {
            if (!NamespaceName.isValid(ns)) continue;
            if (AccountResolver.effectiveAccountOrNone(config, ns, null).isEmpty()) continue;
            namespaces.add(ns);
        }
        return namespaces;
    }

    /**
     * The guest script, run as the agent in a login shell: it checks that the nested isx answers
     * and reaches its Incus, installs its proxy's service unless it runs, then makes {@code inherit}
     * the default of each namespace. It prints {@link #READY} once isx and its proxy answer, and a
     * {@link #NOT_INHERITED} line for each namespace that failed; it exits non-zero only before
     * {@link #READY}.
     */
    static String guestScript(List<String> namespaces) {
        var script = new StringBuilder();
        script.append("command -v isx >/dev/null 2>&1 || { echo 'isx is not installed in this instance' >&2; exit 3; }\n");
        script.append("isx list --format=plain </dev/null >/dev/null || exit 4\n");
        // The proxy's user unit, which a build could not install: once per branch, a few seconds
        script.append("isx proxy status </dev/null >/dev/null 2>&1 || isx proxy install </dev/null >/dev/null")
                .append(" || { echo 'the proxy of the isx inside the instance did not start' >&2; exit 5; }\n");
        script.append("echo ").append(READY).append('\n');
        for (var ns : namespaces) {
            var spec = Container.shellQuote(ns + "=" + AccountResolver.INHERIT);
            script.append("isx account default ").append(spec).append(" </dev/null >/dev/null 2>&1 || echo ")
                    .append(Container.shellQuote(NOT_INHERITED + ns)).append('\n');
        }
        return script.toString();
    }

    /** What the guest script's output says: whether isx answered, and the namespaces it did not inherit. */
    record Outcome(boolean ready, List<String> notInherited) {
        static Outcome of(String output) {
            var ready = false;
            var failed = new ArrayList<String>();
            for (var text : output.split("\n")) {
                var stripped = text.strip();
                if (stripped.equals(READY)) ready = true;
                else if (stripped.startsWith(NOT_INHERITED)) {
                    var ns = stripped.substring(NOT_INHERITED.length());
                    if (NamespaceName.isValid(ns)) failed.add(ns);
                }
            }
            return new Outcome(ready, List.copyOf(failed));
        }
    }

    /** The brief's paragraph for this mode. */
    static String brief() {
        return "Builds: this instance runs an isx and an Incus of its own, separate from the user's host."
                + " Build and branch a candidate there before you stage it, as the '"
                + dev.incusspawn.mcp.WorkshopPlaybook.VERIFY_BUILDS_NAME + "' prompt says:\n\n"
                + dev.incusspawn.mcp.WorkshopPlaybook.verifyBuilds() + "\n\n";
    }
}
