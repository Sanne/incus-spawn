package dev.incusspawn.command;

import dev.incusspawn.Clipboard;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.util.BuildOutput;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.Predicate;

/** A temporary password for a desktop that opted in by creating its private password file. */
final class GuiPassword implements AutoCloseable {
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int LENGTH = 8;
    private static final int UNMANAGED = 42;
    private final String settings;
    private final Thread restore;
    private volatile boolean closed;

    private GuiPassword(String settings) {
        this.settings = settings;
        restore = Thread.ofPlatform().unstarted(() -> TerminalMode.restore(settings));
        Runtime.getRuntime().addShutdownHook(restore);
    }

    static String choose(Prompts prompts, boolean explicit) {
        if (!explicit) {
            var random = new SecureRandom();
            var password = new StringBuilder(LENGTH);
            for (int i = 0; i < LENGTH; i++) password.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
            return password.toString();
        }
        while (true) {
            var answer = prompts.askSecret("New temporary VNC password (8 ASCII letters or digits): ");
            if (answer == null || answer.length == 0) return null;
            var password = new String(answer);
            Arrays.fill(answer, '\0');
            if (password.length() != LENGTH || !password.chars().allMatch(c -> ALPHABET.indexOf(c) >= 0)) {
                BuildOutput.warn("Use exactly 8 letters (A-Z or a-z) or digits (0-9).");
                continue;
            }
            CredentialSetup.received(password);
            var confirm = prompts.askSecret("Repeat the VNC password: ");
            if (confirm == null) return null;
            boolean matches = password.contentEquals(java.nio.CharBuffer.wrap(confirm));
            if (matches) CredentialSetup.received(password);
            Arrays.fill(confirm, '\0');
            if (matches) return password;
            BuildOutput.warn("The passwords differ. Try again.");
        }
    }

    static GuiPassword prepare(IncusClient incus, InstanceName name, Prompts prompts, boolean explicit,
                               boolean start) throws IOException {
        if (prompts == null) return null;
        if (!start) {
            int status = run(incus, name, CHECK, null);
            if (status == UNMANAGED && !explicit) return null;
            if (status != 0) throw new IOException("Check the desktop's private password file in /dev/shm/isx-gui-1000.");
        }
        var clipboard = Clipboard.command();
        var settings = clipboard == null ? null : TerminalMode.settings();
        if (!explicit && settings == null) throw new IOException("No local clipboard or keyboard. Use isx gui --set-password instead.");
        if (explicit) BuildOutput.note("Use a separate password. The instance receives it.");
        var password = choose(prompts, explicit);
        if (password == null) throw new IOException("No VNC password entered.");
        var keys = new GuiPassword(settings);
        try {
            boolean canCopy = settings != null && TerminalMode.singleKey();
            if (!canCopy && !explicit) throw new IOException("Cannot read shortcuts. Use isx gui --set-password instead.");
            if (run(incus, name, (start ? CREATE : CHECK) + UPDATE, password) != 0) throw new IOException("Cannot set the desktop password. Check vncpasswd in the instance.");
            if (canCopy) {
                Thread.ofPlatform().daemon().start(() -> keys.listen(password, text -> Clipboard.copy(clipboard, text)));
                BuildOutput.note("Press c to copy the temporary VNC password. Clipboard history may keep it.");
            }
            return keys;
        } catch (IOException | RuntimeException e) {
            keys.close();
            throw e;
        }
    }

    private void listen(String password, Predicate<String> copy) {
        try {
            while (!closed) {
                int key = Prompts.shortcut();
                if (closed || key < 0) return;
                shortcut(key, password, copy);
            }
        } catch (IOException ignored) {
            if (!closed) BuildOutput.warn("Cannot read the copy shortcut.");
        }
    }

    static void shortcut(int key, String password, Predicate<String> copy) {
        if (key != 'c') return;
        if (copy.test(password)) BuildOutput.note("Password copied. Paste it in your VNC viewer.");
        else BuildOutput.warn("Could not copy the password. Reconnect with --set-password to choose one.");
    }

    @Override public void close() {
        closed = true;
        TerminalMode.restore(settings);
        try {
            Runtime.getRuntime().removeShutdownHook(restore);
        } catch (IllegalStateException ignored) {
            // Ctrl+C already started the hook.
        }
    }

    private static int run(IncusClient incus, InstanceName name, String script, String password) {
        byte[] bytes = password == null ? new byte[0] : (password + "\n").getBytes(StandardCharsets.US_ASCII);
        try {
            var result = GuestExec.in(incus, name.value()).within(Duration.ofSeconds(5))
                    .as(1000, 1000, WorkState.AGENT_HOME, "sh", "-ec", script)
                    .piped(new ByteArrayInputStream(bytes), OutputStream.nullOutputStream(), OutputStream.nullOutputStream());
            return result instanceof GuestExec.Outcome.Exited e ? e.code() : -1;
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static final String DIRECTORY = "dir=/dev/shm/isx-gui-1000\n";
    private static final String ENTER = """
            test ! -L "$dir" && test "$(stat -c %u:%a "$dir")" = 1000:700 || exit 1
            cd "$dir"
            """;
    private static final String CREATE = DIRECTORY + "[ -d \"$dir\" ] || mkdir -m 700 \"$dir\"\n" + ENTER;
    private static final String CHECK = DIRECTORY + "[ -e \"$dir\" ] || exit 42\n" + ENTER + """
            test -f passwd && test ! -L passwd && test "$(stat -c %u:%a passwd)" = 1000:600 || exit 1
            """;
    private static final String UPDATE = """
            umask 077
            tmp=$(mktemp ./new.XXXXXXXX)
            trap 'rm -f "$tmp"' EXIT
            PATH="$PATH:/home/agentuser/.local/bin" vncpasswd -f > "$tmp"
            test "$(stat -c %s "$tmp")" = 8
            mv -fT "$tmp" passwd
            """;
}
