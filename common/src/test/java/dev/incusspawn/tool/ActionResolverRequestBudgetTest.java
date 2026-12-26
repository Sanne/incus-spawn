package dev.incusspawn.tool;

import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.TempHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pins how many Incus round trips building an {@link ActionContext} costs. {@code isx run} pays
 * it before every action, so it is on the same latency path as
 * {@code InstanceLifecycleRequestBudgetTest}'s flows (#979).
 *
 * <p>Budgets are exact: fewer is an improvement, so lower the number here in the same change.
 * Tool resolution reads {@code config.yaml} for feature gates, hence the temporary home.
 */
@ExtendWith(TempHome.class)
class ActionResolverRequestBudgetTest {

    private static final String NAME = "dev-1";
    private static final String TEMPLATE = "tpl-java";

    private static ActionResolver resolver(FakeIncusDaemon daemon) {
        return new ActionResolver(daemon.client(), new ToolDefLoader(), List.of(), Map.of());
    }

    /** The context {@code isx run} gives an action, from its one read of the instance. */
    private static ActionContext runContext(ActionResolver resolver, String name) {
        var instance = resolver.readInstance(name);
        return resolver.buildActionContext(name, instance, TEMPLATE,
                resolver.collectInstalledTools(instance, TEMPLATE), resolver.collectRepos(instance, TEMPLATE));
    }

    private static String buildSource(String tool) {
        var def = new ImageDef();
        def.setTools(List.of(new ToolDef.ToolRef(tool)));
        return new BuildSource(Map.of(TEMPLATE, def), Map.of(), Map.of(), Map.of()).toJson();
    }

    private static void assertBudget(int expected, FakeIncusDaemon daemon, String flow) {
        var requests = daemon.requests();
        assertEquals(expected, requests.size(), () -> flow + " should make " + expected
                + " Incus request(s), made " + requests.size() + ":\n  "
                + String.join("\n  ", requests)
                + "\nMore is a latency regression; fewer is an improvement -- lower the budget.");
    }

    @Test
    void aRunningInstanceIsReadOnceAndNotAskedForItsAddress() {
        var daemon = new FakeIncusDaemon()
                .instance(NAME, "container", "Running", Map.of(
                        Metadata.TYPE, Metadata.TYPE_CLONE,
                        Metadata.STATIC_IP, "10.166.11.99",
                        Metadata.NETWORK_MODE, NetworkMode.PROXY_ONLY.name(),
                        Metadata.BUILD_SOURCE, buildSource("some-tool")))
                .ipFiltering(NAME, "true");
        var context = runContext(resolver(daemon), NAME);
        assertBudget(1, daemon, "isx run's context (running)");

        assertEquals(MachineType.CONTAINER, context.machineType());
        assertEquals("Running", context.status());
        assertEquals("10.166.11.99", context.ipv4(), "the stamped address");
        assertEquals(NetworkMode.PROXY_ONLY.name(), context.networkMode());
        assertEquals(TEMPLATE, context.parent());
        assertEquals(Set.of("some-tool"), context.installedTools(),
                "a clone's tools are the ones it was built with");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Frozen", "Ready"})
    void anInstanceWithoutAStampReportsTheAddressItHolds(String status) {
        // Frozen is paused and Ready is running, so the guest has its network and /state the address.
        var daemon = new FakeIncusDaemon()
                .instance(NAME, "container", status, Map.of())
                .ipFiltering(NAME, "true");
        var context = runContext(resolver(daemon), NAME);
        assertBudget(2, daemon, "isx run's context (" + status + ", no stamp)");
        assertEquals("GET /1.0/instances/" + NAME + "/state", daemon.requests().get(1));
        assertEquals("10.166.11.20", context.ipv4(), "the address the guest holds");
    }

    @Test
    void aStoppedVmWithoutAStampIsNotAskedForState() {
        // A stopped guest holds no address, so its /state has nothing to give.
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped", Map.of());
        var context = runContext(resolver(daemon), NAME);
        assertBudget(1, daemon, "isx run's context (stopped)");

        assertEquals(MachineType.VM, context.machineType());
        assertEquals("Stopped", context.status());
        assertEquals("", context.ipv4());
        assertEquals("", context.networkMode());
    }

    @Test
    void aBaseTemplatesToolsComeFromItsDefinitionsNotItsBuildSource() {
        var daemon = new FakeIncusDaemon().container(TEMPLATE, Map.of(
                Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.BUILD_SOURCE, buildSource("some-tool")));
        var def = new ImageDef();
        def.setTools(List.of(new ToolDef.ToolRef("other-tool")));
        var context = runContext(new ActionResolver(daemon.client(), new ToolDefLoader(), List.of(), Map.of(TEMPLATE, def)),
                TEMPLATE);
        assertBudget(1, daemon, "isx run's context (base template)");
        assertEquals(Set.of("other-tool"), context.installedTools(), "the definition on disk is authoritative");
    }

    @Test
    void aBaseTemplateWhoseDefinitionIsGoneFallsBackToItsBuildSource() {
        var daemon = new FakeIncusDaemon().container(TEMPLATE, Map.of(
                Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.BUILD_SOURCE, buildSource("some-tool")));
        var context = runContext(resolver(daemon), TEMPLATE);
        assertBudget(1, daemon, "isx run's context (base template, YAML deleted)");
        assertEquals(Set.of("some-tool"), context.installedTools(), "what it was built with (#868)");
    }

    @Test
    void collectingInstalledToolsReadsTheInstanceOnce() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(
                Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.BUILD_SOURCE, buildSource("some-tool")));
        var resolver = resolver(daemon);
        var tools = resolver.collectInstalledTools(resolver.readInstance(NAME), TEMPLATE);
        assertBudget(1, daemon, "collectInstalledTools");
        assertEquals(Set.of("some-tool"), tools);
    }

    @Test
    void runResolvesADefaultActionWhoseYamlIsGoneFromOneRead() {
        // isx run on a template whose definitions were deleted: tools from the build source,
        // the reference from the stamp, and the context to run it in with its stamped address, all
        // from one read (#1159).
        var daemon = runningClone(Map.of(Metadata.DEFAULT_ACTION, "some-tool", Metadata.STATIC_IP, "10.166.11.99"));
        var resolver = new ActionResolver(daemon.client(), new ToolDefLoader(),
                List.of(new ActionResolverDefaultCommandTest.Tool("some-tool")), Map.of());
        var instance = resolver.readInstance(NAME);
        var tools = resolver.collectInstalledTools(instance, TEMPLATE);
        var action = ActionResolver.findActionByRef(resolver.defaultActionRef(instance, TEMPLATE),
                resolver.resolveActionsForInstance(NAME, TEMPLATE, tools, List.of()));
        resolver.buildActionContext(NAME, instance, TEMPLATE, tools, List.of());
        IncusClient.ShellPrep.fromInstance(daemon.client(), instance);
        assertInstanceReadOnce(daemon, "isx run's default action (YAML gone)");
        assertEquals("some-tool", action.orElseThrow().toolName(), "the stamped default action");
    }

    @Test
    void runFallsBackToAShellWithItsMenuFromOneRead() {
        // The menu takes the stamped address, so the shell asks no /state.
        var daemon = runningClone(Map.of(Metadata.STATIC_IP, "10.166.11.99"));
        var resolver = resolver(daemon);
        var instance = resolver.readInstance(NAME);
        var tools = resolver.collectInstalledTools(instance, TEMPLATE);
        resolver.resolveActionsForInstance(NAME, TEMPLATE, tools, List.of());
        assertNull(resolver.defaultActionRef(instance, TEMPLATE));
        var prep = IncusClient.ShellPrep.fromInstance(daemon.client(), instance);
        resolver.shellMenu(NAME, instance, TEMPLATE, prep.workdir());
        assertInstanceReadOnce(daemon, "isx run's shell with no default action");
    }

    @Test
    void aShellReadsTheInstanceOnceAndNotItsState() {
        // isx shell and the TUI's shell: every shell has the status bar, so what they run,
        // prepareShell, builds the shell's config and the menu from the one read their preparation
        // made (InstancePrepTest pins that one), and the menu takes the stamped address rather
        // than asking /state (#979).
        var daemon = runningClone(Map.of(Metadata.PARENT, TEMPLATE, Metadata.STATIC_IP, "10.166.11.99"));
        var resolver = resolver(daemon);
        var shell = resolver.prepareShell(NAME, resolver.readInstance(NAME));
        assertEquals("10.166.11.99", shell.menu().context().ipv4());
        assertInstanceReadOnce(daemon, "isx shell's config and status bar menu");
    }

    private static FakeIncusDaemon runningClone(Map<String, String> extra) {
        var config = new java.util.HashMap<>(extra);
        config.put(Metadata.TYPE, Metadata.TYPE_CLONE);
        config.put(Metadata.BUILD_SOURCE, buildSource("some-tool"));
        return new FakeIncusDaemon().instance(NAME, "container", "Running", config).ipFiltering(NAME, "true");
    }

    /** The instance read once and its /state not at all; the shell's subnet check may add its own reads. */
    private static void assertInstanceReadOnce(FakeIncusDaemon daemon, String flow) {
        var instanceRequests = daemon.requests().stream()
                .filter(r -> r.startsWith("GET /1.0/instances/" + NAME))
                .toList();
        assertEquals(List.of("GET /1.0/instances/" + NAME), instanceRequests, () -> flow
                + " should read the instance once and not its /state, made:\n  "
                + String.join("\n  ", daemon.requests()));
    }

    @Test
    void aMissingInstanceFailsRatherThanReadingAsEmpty() {
        var resolver = resolver(new FakeIncusDaemon());
        assertThrows(IncusException.class, () -> resolver.readInstance(NAME));
    }

    @Test
    void aCloneWithBuildSourceNeverLoadsTemplateDefinitionsForShellOrNamedAction() {
        var daemon = runningClone(Map.of(Metadata.PARENT, TEMPLATE, Metadata.STATIC_IP, "10.166.11.99"));
        var loads = new java.util.concurrent.atomic.AtomicInteger();
        var resolver = new ActionResolver(daemon.client(), new ToolDefLoader(), List.of(),
                () -> {
                    loads.incrementAndGet();
                    return Map.of();
                }, null);

        var instance = resolver.readInstance(NAME);
        var shell = resolver.prepareShell(NAME, instance);
        assertEquals("10.166.11.99", shell.menu().context().ipv4());

        var tools = resolver.collectInstalledTools(instance, TEMPLATE);
        var repos = resolver.collectRepos(instance, TEMPLATE);
        var context = resolver.buildActionContext(NAME, instance, TEMPLATE, tools, repos);
        assertEquals("10.166.11.99", context.ipv4());
        assertEquals(Set.of("some-tool"), context.installedTools());
        assertEquals(0, loads.get(), "template YAML definitions should not be loaded when BUILD_SOURCE is complete");
        assertInstanceReadOnce(daemon, "isx shell on a clone with STATIC_IP");
    }
}
