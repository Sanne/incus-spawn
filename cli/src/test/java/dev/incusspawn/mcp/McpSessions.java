package dev.incusspawn.mcp;

/** Session stamps for tests outside this package. */
public final class McpSessions {

    private McpSessions() {
    }

    /** The {@code mcp-session} stamp of a session this test's own process would be, so one that is alive. */
    public static String current() {
        return SessionId.current().toString();
    }
}
