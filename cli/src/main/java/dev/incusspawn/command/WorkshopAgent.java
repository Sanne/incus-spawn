package dev.incusspawn.command;

import dev.incusspawn.incus.Container;
import dev.incusspawn.proxy.McpClientRegistration;
import dev.incusspawn.tool.ClaudeSetup;
import dev.incusspawn.tool.ToolSetup;

import java.util.Collection;
import java.util.List;

/**
 * The coding agents {@code isx workshop} runs, which are the ones the workshop server is registered
 * in on every start ({@link McpClientRegistration#WORKSHOP}, #3339), each with how it starts on a
 * first message and how it comes back to its conversation.
 *
 * <p>An agent that takes no first message on its command line starts empty, and the person is told
 * to point it at the brief the launcher leaves in the instance ({@link #BRIEF_PATH}).
 */
enum WorkshopAgent {
    CLAUDE("claude", "Claude Code") {
        @Override String start(String prompt) { return "claude " + Container.shellQuote(prompt); }
    },
    CODEX("codex", "Codex") {
        @Override String start(String prompt) { return "codex " + Container.shellQuote(prompt); }
    },
    PI("pi", "Pi") {
        @Override String start(String prompt) { return "pi " + Container.shellQuote(prompt); }
    },
    OPENCODE("opencode", "opencode") {
        @Override String start(String prompt) { return "opencode --prompt " + Container.shellQuote(prompt); }
    },
    /** Antigravity CLI takes no first message in its interactive mode: it starts empty. */
    ANTIGRAVITY("antigravity", "Antigravity CLI") {
        @Override String start(String prompt) { return null; }
    };

    /** Where the launcher leaves the brief in the instance, readable by the agent. */
    static final String BRIEF_PATH = "/home/agentuser/WORKSHOP.md";

    /** The tool's name, as a template's {@code tools:} names it. */
    final String tool;
    /** How a message names it. */
    final String label;

    WorkshopAgent(String tool, String label) {
        this.tool = tool;
        this.label = label;
    }

    /** The command that starts it on {@code prompt}, as its first message; null when it takes none. */
    abstract String start(String prompt);

    /**
     * The command that brings it back to its newest conversation, or starts one: the tool's own
     * action, which the shell menu and the TUI run too, else the bare agent.
     */
    String resume(Collection<ToolSetup> tools) {
        for (var setup : tools) {
            if (!setup.name().equals(tool)) continue;
            var actions = setup.actions();
            if (!actions.isEmpty() && actions.getFirst().getCommand() != null) return actions.getFirst().getCommand();
        }
        return switch (this) {
            case CLAUDE -> ClaudeSetup.actionCommand("claude --continue", "claude");
            case ANTIGRAVITY -> "agy";
            default -> tool;
        };
    }

    /** {@link #resume}, with {@code prompt} as its next message; null for an agent isx cannot resume on a message. */
    String resumeWith(String prompt) {
        if (this != CLAUDE) return null;
        var message = Container.shellQuote(prompt);
        return ClaudeSetup.actionCommand("claude --continue " + message, "claude " + message);
    }

    /** The agent of {@code tools}, a template's tool names: {@code preferred} when it is one of them, else the first in this order; null for none. */
    static WorkshopAgent of(Collection<String> tools, String preferred) {
        for (var agent : values()) {
            if (agent.tool.equals(preferred) && tools.contains(agent.tool)) return agent;
        }
        for (var agent : values()) {
            if (tools.contains(agent.tool)) return agent;
        }
        return null;
    }

    /** The agent whose title, as {@link HostAgentProbe#title} gives it, is {@code title}; null for none. */
    static WorkshopAgent titled(String title) {
        for (var agent : values()) {
            if (HostAgentProbe.title(agent.tool).equals(title)) return agent;
        }
        return null;
    }

    /** The tool names of every agent, for a message that lists them. */
    static List<String> toolNames() {
        return java.util.Arrays.stream(values()).map(a -> a.tool).toList();
    }
}
