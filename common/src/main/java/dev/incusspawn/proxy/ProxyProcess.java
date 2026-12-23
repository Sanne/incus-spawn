package dev.incusspawn.proxy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * Whether a process is an isx proxy, by the program it runs (#3400). The PID isx signals comes
 * from whatever answered {@code /health}, or holds its port, and SIGUSR1 ends a process that does
 * not handle it, so {@link ProxyService} sends a proxy signal only to a process this recognises.
 *
 * <p>Each install channel's way to run the proxy must be recognised: the native binary, the
 * {@code java -jar .../quarkus-run.jar} of {@code install.sh}, and JBang's
 * {@code java -classpath .../isx-proxy-runner.jar}. This tells a proxy from another program by
 * accident or mistake; a process of the same user can take the name.
 */
final class ProxyProcess {

    /** The installed binary, and the release assets named after it. */
    private static final String INSTALLED = "isx-proxy";
    /** What the build names the native binary, the uber-jar and the application jar. */
    private static final String BUILT = "incus-spawn-proxy-";

    private ProxyProcess() {}

    /** False as well when the process is gone. */
    static boolean is(long pid) {
        // `kill` would take 0 or a negative PID for a process group
        if (pid <= 0) return false;
        var info = ProcessHandle.of(pid).map(ProcessHandle::info).orElse(null);
        if (info == null) return false;
        return is(info.command().orElseGet(() -> startedAs(pid)), info.arguments().orElse(new String[0]));
    }

    /**
     * The program as the process was started, where Linux does not let this one read which it runs:
     * that takes the same group as well as the same user, and the service can start the proxy through
     * {@code sg incus-admin}, so a plain shell's isx may have another group. Empty when unknown.
     */
    static String startedAs(long pid) {
        try {
            var line = Files.readString(Path.of("/proc", String.valueOf(pid), "cmdline"), StandardCharsets.ISO_8859_1);
            var end = line.indexOf('\0');
            return end < 0 ? line : line.substring(0, end);
        } catch (IOException e) {
            return "";
        }
    }

    static boolean is(String command, String... arguments) {
        // A binary replaced by an upgrade reads "isx-proxy (deleted)" on Linux: a prefix still matches
        var program = command.substring(command.lastIndexOf('/') + 1);
        if (named(program)) return true;
        return (program.equals("java") || program.equals("java (deleted)")) && runsProxyJar(arguments);
    }

    private static boolean named(String file) {
        return file.startsWith(INSTALLED) || file.startsWith(BUILT);
    }

    /** Only java's own options are read, never the arguments of the program it runs. */
    private static boolean runsProxyJar(String[] arguments) {
        for (int i = 0; i < arguments.length; i++) {
            var option = arguments[i];
            if (!option.startsWith("-")) return false; // the main class
            var value = i + 1 < arguments.length ? arguments[i + 1] : "";
            switch (option) {
                case "-jar" -> {
                    return isProxyJar(value);
                }
                case "-cp", "-classpath", "--class-path" -> {
                    for (int from = 0, to; from <= value.length(); from = to + 1) {
                        to = value.indexOf(':', from);
                        if (to < 0) to = value.length();
                        if (isProxyJar(value.substring(from, to))) return true;
                    }
                    i++;
                }
                default -> {
                    // "--add-opens x" takes the next argument, "--add-opens=x" and "-Xmx1g" do not
                    if (option.startsWith("--") && option.indexOf('=') < 0 && !value.startsWith("-")) i++;
                }
            }
        }
        return false;
    }

    private static boolean isProxyJar(String jar) {
        var file = jar.substring(jar.lastIndexOf('/') + 1);
        if (named(file)) return file.endsWith(".jar");
        // Every Quarkus application has a quarkus-run.jar: the application jar beside it says which
        return file.equals("quarkus-run.jar") && holdsProxyApplication(jar);
    }

    private static boolean holdsProxyApplication(String quarkusRun) {
        try (var jars = Files.newDirectoryStream(Path.of(quarkusRun).resolveSibling("app"), BUILT + "*.jar")) {
            return jars.iterator().hasNext();
        } catch (IOException | DirectoryIteratorException | InvalidPathException e) {
            return false;
        }
    }
}
