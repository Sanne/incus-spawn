package dev.incusspawn.tool;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDef.ActionEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShellMenuTest {

    private static final String NAME = "dev-1";
    private static final String TEMPLATE = "tpl-dev";

    @TempDir
    Path home;
    private String originalHome;

    @BeforeEach
    void isolateHome() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", originalHome);
    }

    private static ActionResolver resolver(FakeIncusDaemon daemon) {
        return new ActionResolver(daemon.client(), new ToolDefLoader(), List.of(), Map.of());
    }

    private static FakeIncusDaemon daemon() {
        return new FakeIncusDaemon().container(NAME, Map.of(Metadata.PARENT, TEMPLATE));
    }

    private static ToolAction action(String tool, String id, String type, boolean shellMenu,
                                     ActionContext.RepoInfo repo) {
        return action(tool, id, type, shellMenu, repo, id == null ? "x" : id.substring(0, 1));
    }

    private static ToolAction action(String tool, String id, String type, boolean shellMenu,
                                     ActionContext.RepoInfo repo, String shortcut) {
        var entry = new ActionEntry();
        entry.setShortcut(shortcut);
        entry.setId(id);
        entry.setLabel(tool + " " + id);
        entry.setType(type);
        entry.setShellMenu(shellMenu);
        return repo == null ? new YamlToolAction(tool, entry) : new YamlToolAction(tool, entry, repo);
    }

    @Test
    void aMenuFromAnInstanceReadBeforeItsStartAsksIncusNothing() {
        // isx branch and the TUI's branch build it from the instance they read before the start,
        // so the status bar adds no request to the branch path: the address is the stamped one.
        var daemon = new FakeIncusDaemon().container(NAME,
                Map.of(Metadata.PARENT, TEMPLATE, Metadata.STATIC_IP, "10.166.11.9"));
        var resolver = resolver(daemon);
        var instance = resolver.readInstance(NAME);
        var before = daemon.requests().size();
        var menu = resolver.shellMenu(NAME, instance, TEMPLATE, null);
        assertEquals(before, daemon.requests().size(), () -> "the menu made requests of its own:\n  "
                + String.join("\n  ", daemon.requests().subList(before, daemon.requests().size())));
        assertEquals("10.166.11.9", menu.context().ipv4());
        assertEquals(TEMPLATE, menu.context().parent());
    }

    @Test
    void anInstanceWithoutATemplateGetsNoMenu() {
        var daemon = daemon();
        var resolver = resolver(daemon);
        var instance = resolver.readInstance(NAME);
        var before = daemon.requests().size();
        assertSame(ShellMenu.NONE, resolver.shellMenu(NAME, instance, "", null));
        assertEquals(before, daemon.requests().size());
    }

    @Test
    void aRunningInstanceShowsItsStampedAddressWithoutAskingForIt() {
        // Every shell has the bar, so its menu must not add /state to the shell path.
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running",
                Map.of(Metadata.PARENT, TEMPLATE, Metadata.STATIC_IP, "10.166.11.9"));
        var resolver = resolver(daemon);
        var instance = resolver.readInstance(NAME);
        var before = daemon.requests().size();
        var menu = resolver.shellMenu(NAME, instance, TEMPLATE, null);
        assertEquals(List.of(), daemon.requests().subList(before, daemon.requests().size()));
        assertEquals("10.166.11.9", menu.context().ipv4());
    }

    @Test
    void aRunningAirgappedInstanceIsNotAskedForAnAddressItCannotHave() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running",
                Map.of(Metadata.PARENT, TEMPLATE, Metadata.NETWORK_MODE, "AIRGAP"));
        var resolver = resolver(daemon);
        var instance = resolver.readInstance(NAME);
        var before = daemon.requests().size();
        var menu = resolver.shellMenu(NAME, instance, TEMPLATE, null);
        assertEquals(List.of(), daemon.requests().subList(before, daemon.requests().size()));
        assertEquals("", menu.context().ipv4());
    }

    @Test
    void aRunningInstanceWithoutAStampIsAskedForItsAddress() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running",
                Map.of(Metadata.PARENT, TEMPLATE));
        var resolver = resolver(daemon);
        var instance = resolver.readInstance(NAME);
        var before = daemon.requests().size();
        resolver.shellMenu(NAME, instance, TEMPLATE, null);
        assertEquals(List.of("GET /1.0/instances/" + NAME + "/state"),
                daemon.requests().subList(before, daemon.requests().size()));
    }

    @Test
    void offersOnlyUrlActionsThatOptIn() {
        // A command action's process would share the session's raw tty with the shell.
        var url = action("vscode-remote", "open", "url", true, null);
        var command = action("tool", "cmd", "command", true, null);
        var notOptedIn = action("tool", "quiet", "url", false, null);
        var inContainer = action("tool", "sh", "shell", true, null);

        var menu = ShellMenu.of(List.of(url, notOptedIn, command, inContainer), null, null);
        assertEquals(List.of(url), menu.actions());
    }

    @Test
    void actionsWithoutAnIdAreAllOffered() {
        var docs = action("tool", null, "url", true, null, "k");
        var site = action("tool", null, "url", true, null, "w");
        assertEquals(List.of(docs, site), ShellMenu.of(List.of(docs, site), null, null).actions());
    }

    @Test
    void aRepoActionIsOfferedOnceForTheRepoTheSessionStartsIn() {
        var a = new ActionContext.RepoInfo("a", "/home/agentuser/a", "u");
        var b = new ActionContext.RepoInfo("b", "/home/agentuser/b", "u");
        // One declaration, expanded once per repo.
        var open = new ActionEntry();
        open.setId("open");
        open.setType("url");
        open.setShellMenu(true);
        open.setShortcut("o");
        ToolAction openA = new YamlToolAction("vscode-remote", open, a);
        ToolAction openB = new YamlToolAction("vscode-remote", open, b);

        assertEquals(List.of(openB), ShellMenu.of(List.of(openA, openB), "/home/agentuser/b", null).actions());
        assertEquals(List.of(openB), ShellMenu.of(List.of(openA, openB), "/home/agentuser/b/src", null).actions());
        assertEquals(List.of(openA), ShellMenu.of(List.of(openA, openB), "/home/agentuser/bb", null).actions());
        assertEquals(List.of(openA), ShellMenu.of(List.of(openA, openB), "/elsewhere", null).actions());
        assertEquals(List.of(openA), ShellMenu.of(List.of(openA, openB), null, null).actions());
    }

    @Test
    void twoRepoActionsOfOneToolAreBothOffered() {
        var a = new ActionContext.RepoInfo("a", "/home/agentuser/a", "u");
        var open = action("idea-backend", "open", "url", true, a);
        var other = action("idea-backend", "other", "url", true, a, "t");

        var menu = ShellMenu.of(List.of(open, other), "/home/agentuser/a", null);
        assertTrue(menu.actions().containsAll(List.of(open, other)));
    }

    @Test
    void twoIdLessRepoActionsOfOneToolAreBothOffered() {
        var a = new ActionContext.RepoInfo("a", "/home/agentuser/a", "u");
        var b = new ActionContext.RepoInfo("b", "/home/agentuser/b", "u");
        var gateway = new ActionEntry();
        gateway.setType("url");
        gateway.setShellMenu(true);
        gateway.setShortcut("g");
        var docs = new ActionEntry();
        docs.setType("url");
        docs.setShellMenu(true);
        docs.setShortcut("k");
        List<ToolAction> actions = List.of(
                new YamlToolAction("idea-backend", gateway, a), new YamlToolAction("idea-backend", gateway, b),
                new YamlToolAction("idea-backend", docs, a), new YamlToolAction("idea-backend", docs, b));

        var menu = ShellMenu.of(actions, "/home/agentuser/b", null).actions();
        assertEquals(List.of(actions.get(1), actions.get(3)), menu);
    }

    @Test
    void anActionWithoutOneUsableKeyIsLeftOut() {
        var ok = action("tool", "ok", "url", true, null, "v");
        var none = action("tool", "none", "url", true, null, null);
        var word = action("tool", "word", "url", true, null, "vs");
        var nonAscii = action("tool", "accent", "url", true, null, "é");
        var space = action("tool", "space", "url", true, null, " ");

        assertEquals(List.of(ok), ShellMenu.of(List.of(none, word, ok, nonAscii, space), null, null).actions());
        assertEquals(List.of(), ShellMenu.of(List.of(none, word), null, null).actions(),
                "a menu of only unusable entries is empty, so F12 stays the shell's");
    }

    @Test
    void theMenusOwnKeysAreNoToolsToTake() {
        // The bar's own entries are on them: an action there would be shown beside one and never run
        var ok = action("tool", "ok", "url", true, null, "v");
        var lower = action("tool", "lower", "url", true, null, "d");
        var upper = action("tool", "upper", "url", true, null, "D");
        var reset = action("tool", "reset", "url", true, null, "R");
        var copy = action("tool", "copy", "url", true, null, "c");
        // Reserved outside tmux too, where the entry is not offered, so a key means one thing
        var split = action("tool", "split", "url", true, null, "S");
        assertEquals('d', ShellMenu.LEAVE_KEY);
        assertEquals(List.of(ok), ShellMenu.of(List.of(lower, ok, upper, reset, copy, split), null, null).actions());
    }

    @Test
    void ofTwoActionsOnOneKeyOnlyTheFirstIsOffered() {
        var first = action("tool", "first", "url", true, null, "v");
        var sameKey = action("tool", "second", "url", true, null, "V");
        var other = action("tool", "other", "url", true, null, "o");

        assertEquals(List.of(first, other), ShellMenu.of(List.of(first, sameKey, other), null, null).actions());
    }
}
