package dev.incusspawn.mcp;

import dev.incusspawn.incus.InstanceNames;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.workshop.StagingStore;

import java.io.IOException;
import java.util.Map;
import java.util.function.Function;

/**
 * The one workshop session an {@code isx mcp --workshop} process serves (#3338): the instance the
 * proxy named, and the session id read from that instance's own {@link Metadata#WORKSHOP_SESSION}
 * stamp, never from anything the guest sends. The id names the session's staging directory, so
 * every read grant and every staged file this process touches is that session's.
 *
 * <p>Checked again before every tool call ({@link #requireCurrent}): an instance whose stamp now
 * holds another id, or none, or that gained a coordinator's grant, belongs to another session,
 * and is refused, as the proxy refuses it from its next keepalive tick.
 */
final class WorkshopBinding {

    /** Why this process may not serve the instance; the message is for the session's log. */
    static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    private final String instance;
    private final String sessionId;
    private final Function<String, Map<String, String>> metadata;

    private WorkshopBinding(String instance, String sessionId, Function<String, Map<String, String>> metadata) {
        this.instance = instance;
        this.sessionId = sessionId;
        this.metadata = metadata;
    }

    /**
     * Bind to {@code instance}'s workshop session: it must carry a well-formed stamp, no
     * {@code mcp-caller} grant, and a staging session the host opened for it.
     */
    static WorkshopBinding bind(Function<String, Map<String, String>> metadata, String instance, StagingStore store)
            throws Refused {
        if (instance == null || !InstanceNames.isValid(instance)) {
            throw new Refused("isx mcp --workshop serves one workshop instance, named by --caller-instance; "
                    + "the proxy runs it for each connection to mcp.isx.internal/workshop");
        }
        Map<String, String> config;
        try {
            config = metadata.apply(instance);
        } catch (RuntimeException e) {
            throw new Refused("could not read instance '" + instance + "': " + OutputFormat.oneLine(String.valueOf(e.getMessage())));
        }
        var session = sessionOf(config);
        if (session == null) {
            throw new Refused("instance '" + instance + "' may not call the workshop server: it is not a workshop instance");
        }
        if (Metadata.isMcpCaller(config)) {
            throw new Refused("instance '" + instance + "' may not call the workshop server: it is also an MCP client");
        }
        try {
            var manifest = store.load(session);
            if (manifest.isEmpty()) {
                throw new Refused("instance '" + instance + "' has no workshop session on this host");
            }
            var owner = manifest.get().metadata().instanceName();
            // A session that names no instance is bound to none: fail closed
            if (owner == null || !owner.equals(instance)) {
                throw new Refused("the workshop session of instance '" + instance + "' belongs to another instance");
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new Refused("could not read the workshop session of instance '" + instance + "': "
                    + OutputFormat.oneLine(String.valueOf(e.getMessage())));
        }
        return new WorkshopBinding(instance, session, metadata);
    }

    /** The stamp's session id, or null when it holds none that is well formed. */
    private static String sessionOf(Map<String, String> config) {
        if (config == null) return null;
        var value = config.get(Metadata.WORKSHOP_SESSION);
        return Metadata.isWorkshopSession(value) ? value : null;
    }

    /**
     * Refuse the call unless the instance still carries this session's stamp and no
     * coordinator's grant. A failed read refuses too: a call never runs on a guess.
     */
    void requireCurrent() {
        Map<String, String> config;
        try {
            config = metadata.apply(instance);
        } catch (RuntimeException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not confirm this workshop session ("
                    + OutputFormat.oneLine(String.valueOf(e.getMessage())) + "); try again.");
        }
        if (!sessionId.equals(sessionOf(config)) || Metadata.isMcpCaller(config)) {
            throw new ToolError(ToolError.Code.REFUSED, "This workshop session has ended. "
                    + "Ask the user to start isx workshop again.");
        }
    }

    String instance() {
        return instance;
    }

    String sessionId() {
        return sessionId;
    }

    /** How the audit log names the session. */
    String label() {
        return "workshop:" + instance + ":" + sessionId;
    }
}
