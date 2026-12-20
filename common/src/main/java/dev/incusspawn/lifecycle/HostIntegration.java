package dev.incusspawn.lifecycle;

import dev.incusspawn.config.BuildSource;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.Output;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.List;

/**
 * What isx does on the host for an instance whose template installs a given tool (#1720): the host
 * half of a tool, such as registering the instance with the host's herdr or hc. The guest half is the
 * tool's own definition. This is the case of an orchestrator with no lifecycle hooks of its own,
 * which only knows a list of machines: isx tells it about the instances it should list.
 *
 * <p>Built-in Java only, never declared by a definition: a tool definition a cloned repository
 * ships must not make isx run commands on the host. And an instance whose build used a
 * project-local definition, or whose lineage is untrusted, gets none, since its tool of that name
 * may be the project's own ({@link #trusted}).
 */
public interface HostIntegration {

    /** The tool whose presence in the instance's build turns this on. */
    String tool();

    /**
     * Whether there is nothing to do for this instance any more: asked before the build is parsed,
     * so a start of an instance already done costs nothing but this answer.
     */
    boolean done(String name);

    /**
     * After the instance has started for use: its branch's start, or any later start that
     * prepares it ({@code isx shell}, {@code isx start}, the TUI, {@code isx mcp}). Called on
     * every such start, so it must cost nothing once done; {@code instance} is a read the caller
     * already holds. Never throws: what failed is a warning to {@code out}.
     */
    void started(IncusClient incus, String name, JqValue instance, Output out);

    /**
     * Before isx stops the instance ({@code isx stop}, the TUI, {@code isx mcp}), under its stop
     * mark: a tool that would start it again, such as herdr reconnecting, is told to leave it be.
     * Must cost nothing but a read of host state when there is nothing to do. Never throws.
     */
    default void stopping(String name, Output out) {
    }

    /** After a stop that {@link #stopping} preceded failed: undo it, the instance still runs. Never throws. */
    default void stopFailed(String name, Output out) {
    }

    /** How the tool is named in what isx prints, such as {@code Rex}. */
    String shownName();

    /**
     * How the instance details name what registered the instance: the {@link #tool}, unless two
     * integrations share one, as herdr's two programs do.
     */
    default String registeredAs() {
        return tool();
    }

    /**
     * After the instance was deleted, whatever its template: its config is gone. Never throws.
     * Returns whether it removed the instance from the tool, which the caller says once its own
     * live step has ended, as the first start said it added it; a warning goes to {@code out}.
     */
    boolean destroyed(String name, Output out);

    /**
     * Whether this integration registered the instance with its tool and has not removed it: what
     * the instance details show. A read of host state only, never a host command or Incus.
     */
    boolean registered(String name);

    /**
     * Whether the tool reaches the instance through its {@link dev.incusspawn.ssh.SshKeyManager#startAlias},
     * whose Host block is then written again whenever the instance's own is. A read of host state only.
     */
    default boolean usesStartAlias(String name) {
        return false;
    }

    /** Whether any integration {@link #usesStartAlias uses} the instance's start alias. */
    static boolean anyUsesStartAlias(String name) {
        return BUILT_IN.stream().anyMatch(integration -> integration.usesStartAlias(name));
    }

    /** The built-in host integrations; the directory is looked up per call, never at image build time. */
    List<HostIntegration> BUILT_IN = List.of(
            new HerdrIntegration(HostCommands.SYSTEM, dev.incusspawn.Environment::herdrMachinesDir),
            new HcIntegration(HostCommands.SYSTEM, dev.incusspawn.Environment::hcMachinesDir),
            new RexIntegration(HostCommands.SYSTEM, dev.incusspawn.Environment::rexHostsDir));

    /** {@link #started} of every integration whose tool the instance's build installed. */
    static void startedAll(IncusClient incus, String name, JqValue instance, Output out) {
        if (instance == null) return;
        var buildSource = instance.path("config").pathText(Metadata.BUILD_SOURCE, "");
        for (var integration : BUILT_IN) {
            if (integration.done(name)) continue;
            if (BuildSource.installs(buildSource, integration.tool())) integration.started(incus, name, instance, out);
        }
    }

    /** The {@link #registeredAs} names of the host integrations that registered {@code name}, in {@link #BUILT_IN} order. */
    static List<String> registeredWith(String name) {
        return BUILT_IN.stream().filter(integration -> integration.registered(name)).map(HostIntegration::registeredAs).toList();
    }

    /** {@link #stopping} of every integration: what it recorded for the instance decides, not its build. */
    static void stoppingAll(String name, Output out) {
        for (var integration : BUILT_IN) integration.stopping(name, out);
        // Not an integration, but told at the same point of every stop isx makes
        ZmxSocketForward.stopping(name);
    }

    /**
     * {@link #stopFailed} of every integration, unless the instance stopped after all: a stop that
     * failed late, such as on its timeout, may still have stopped it. Never throws.
     */
    static void stopFailedAll(IncusClient incus, String name, Output out) {
        try {
            var instance = incus.instanceMetadataOrThrow(name);
            if (instance == null || "Stopped".equals(instance.path("status").asText(""))) return;
        } catch (RuntimeException e) {
            // Taken as still running: a machine left disabled for a running instance is the worse outcome
        }
        for (var integration : BUILT_IN) integration.stopFailed(name, out);
        // Still running, so the links stoppingAll removed are made again
        ZmxSocketForward.ensureSymlink(name, Output.diagnosticsTo(said -> { }));
    }

    /**
     * Run {@code stop}, the caller's stop of the instance under its lock and mark, between
     * {@link #stoppingAll} and, when it throws, {@link #stopFailedAll}.
     */
    static void stopAll(IncusClient incus, String name, Output out, Runnable stop) {
        stoppingAll(name, out);
        try {
            stop.run();
        } catch (RuntimeException e) {
            stopFailedAll(incus, name, out);
            throw e;
        }
    }

    /** {@link #destroyed} of every integration; returns the {@link #shownName}s of those that removed the instance. */
    static List<String> destroyedAll(String name, Output out) {
        var removedFrom = new java.util.ArrayList<String>();
        for (var integration : BUILT_IN) {
            if (integration.destroyed(name, out)) removedFrom.add(integration.shownName());
        }
        return List.copyOf(removedFrom);
    }

    /**
     * Whether a host integration may act for {@code instance}: built from trusted definitions
     * only, with a trusted lineage. A project-local tool may share a built-in's name.
     */
    static boolean trusted(JqValue instance) {
        return trustedConfig(instance.path("config"));
    }

    /**
     * {@link #trusted} of an instance's {@code config}: the gate the proxy's Rex bridge applies
     * too, so a listener never serves what a host integration would refuse (#3393).
     */
    static boolean trustedConfig(JqValue config) {
        return Metadata.untrustedReason(key -> config.pathText(key, "")).isEmpty()
                && !BuildSource.usedProjectLocal(config.pathText(Metadata.BUILD_SOURCE, ""));
    }
}
