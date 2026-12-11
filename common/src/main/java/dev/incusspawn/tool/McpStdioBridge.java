package dev.incusspawn.tool;

import dev.incusspawn.incus.Container;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * Codex and Antigravity CLI use this stdio-to-Streamable-HTTP bridge to read the coordinator's
 * credential from the instance secret file on each request. Antigravity CLI also uses it for
 * servers with a bearer token in an environment variable. The bridge runs under Node as the
 * agent. Root owns the script in the guest.
 */
public final class McpStdioBridge {

    /** Where the guest has it. */
    public static final String PATH = "/usr/local/lib/isx/mcp-bridge.cjs";
    private static final String RESOURCE = "mcp/isx-mcp-bridge.cjs";

    private McpStdioBridge() {}

    /** The script's source. */
    public static String script() {
        try (var in = McpStdioBridge.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException(RESOURCE + " is missing from the classpath");
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Puts the script in the guest, readable and never writable by the agent. */
    public static void install(Container c) {
        c.sh("install -d -m 755 -o root -g root " + PATH.substring(0, PATH.lastIndexOf('/'))).assertSuccess("Failed to create the MCP bridge's directory");
        c.writeFile(PATH, script());
        c.sh("chown root:root " + PATH + " && chmod 0644 " + PATH).assertSuccess("Failed to install the MCP bridge");
    }

    /** The command and arguments that run the bridge to {@code url}, the token read from {@code variable} when agy starts the bridge. */
    public static List<String> commandForBearer(String url, String variable) {
        return List.of("node", PATH, "--url", url, "--bearer-env", variable);
    }
}
