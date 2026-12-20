package dev.incusspawn.mcp;

/**
 * The workshop server's {@code craft-template} playbook for the launcher ({@code isx workshop},
 * #3339), which hands it to the agent as its first message, so an agent that cannot fetch an MCP
 * prompt by itself still starts from it. The server still serves it as a prompt.
 */
public final class WorkshopPlaybook {

    private WorkshopPlaybook() {}

    /** The name the server serves it under. */
    public static final String PROMPT_NAME = McpPrompt.CRAFT_TEMPLATE.name();

    /** Its text. */
    public static String text() {
        return McpPrompt.CRAFT_TEMPLATE.text();
    }

    /** The name of the playbook for a workshop with a nested isx ({@code --verify-builds}, #3342). */
    public static final String VERIFY_BUILDS_NAME = McpPrompt.VERIFY_BUILDS.name();

    /** Its text. */
    public static String verifyBuilds() {
        return McpPrompt.VERIFY_BUILDS.text();
    }
}
