package dev.incusspawn.tool;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

import dev.incusspawn.Warnings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * What the shell status bar's F12 menu offers in one {@code isx shell} session, and the context
 * its actions run against. Callers build it from an instance they already read, so the menu adds
 * no read of its own; {@link #NONE} is a shell with no template to take actions from.
 */
public record ShellMenu(List<ToolAction> actions, ActionContext context) {

    public static final ShellMenu NONE = new ShellMenu(List.of(), null);

    /**
     * The key of the menu's own entry, which leaves the session (Detach or Disconnect). No tool's
     * action may take it, in either case.
     */
    public static final char LEAVE_KEY = 'd';

    /** The key of the menu's own entry that puts back the modes a program left on the terminal. */
    public static final char RESET_KEY = 'r';

    /** The key of the menu's own entry that sends the instance's name to the terminal's clipboard. */
    public static final char COPY_KEY = 'c';

    /**
     * The key of the menu's own entry that opens a second shell in a split of the host's tmux. It
     * is offered only inside tmux, and reserved everywhere, so a tool's key means the same thing
     * whichever terminal the person is in.
     */
    public static final char SPLIT_KEY = 's';

    /**
     * What the menu's own entry on {@code key} is for, in either case, or null when the key is
     * free for a tool's action.
     */
    public static String ownEntryFor(char key) {
        return switch (Character.toLowerCase(key)) {
            case LEAVE_KEY -> "for leaving the session";
            case RESET_KEY -> "for resetting the terminal";
            case COPY_KEY -> "for copying the instance's name";
            case SPLIT_KEY -> "for a second shell in a split";
            default -> null;
        };
    }

    /** Where a shell opens when the template names no {@code workdir}. */
    public static final String DEFAULT_WORKDIR = "/home/agentuser";

    /**
     * The menu-eligible actions among {@code actions}: {@code url} actions with
     * {@code shell_menu: true}. Only those, since the menu runs them while the shell owns the
     * terminal, and a {@code command} action's process would share the raw tty with the session.
     * An {@code expand: repos} action is offered once, for the repo the session starts in
     * ({@code workdir}, or the home directory), falling back to its first repo. Each entry needs a
     * key of its own: one without a single printable ASCII shortcut could not be run, and of two
     * with the same key (in either case) only the first ever would, so those are left out, and so
     * is one that asks for a key of the menu's own entries ({@link #ownEntryFor}).
     */
    public static ShellMenu of(List<ToolAction> actions, String workdir, ActionContext context) {
        var effectiveWorkdir = workdir == null || workdir.isBlank() ? DEFAULT_WORKDIR : workdir;
        var chosen = new LinkedHashMap<Object, ToolAction>();
        for (var action : actions) {
            if (!action.isShellMenu() || !action.type().map(YamlToolAction.TYPE_URL::equals).orElse(false)) {
                continue;
            }
            if (action.repoPath().isEmpty()) {
                chosen.put(action, action);
                continue;
            }
            // One entry per expanded action, whichever of its repos the session starts in.
            var key = action.expandedFrom();
            var repo = action.repoPath().get();
            var inWorkdir = effectiveWorkdir.equals(repo) || effectiveWorkdir.startsWith(repo + "/");
            if (!chosen.containsKey(key) || inWorkdir) {
                chosen.put(key, action);
            }
        }
        var byKey = new LinkedHashMap<Character, ToolAction>();
        for (var action : chosen.values()) {
            var key = action.shortcut().filter(s -> s.length() == 1 && s.charAt(0) > ' ' && s.charAt(0) < 0x7F);
            if (key.isEmpty()) {
                Warnings.warn(format("Action '%s' of %s is left out of the shell menu: its shortcut must be one printable ASCII key",
                        line(action.label()), line(action.toolName())));
                continue;
            }
            var ownEntry = ownEntryFor(key.get().charAt(0));
            if (ownEntry != null) {
                Warnings.warn(format("Action '%s' of %s is left out of the shell menu: the key %s is the menu's own, %s",
                        line(action.label()), line(action.toolName()), line(key.get()), line(ownEntry)));
                continue;
            }
            var previous = byKey.putIfAbsent(Character.toLowerCase(key.get().charAt(0)), action);
            if (previous != null) {
                Warnings.warn(format("Action '%s' of %s is left out of the shell menu: '%s' already uses the key %s",
                        line(action.label()), line(action.toolName()), line(previous.label()), line(key.get())));
            }
        }
        return new ShellMenu(new ArrayList<>(byKey.values()), context);
    }
}
