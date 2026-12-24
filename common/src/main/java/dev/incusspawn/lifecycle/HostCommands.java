package dev.incusspawn.lifecycle;

import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.util.TerminalText;
import java.time.Duration;
import java.util.List;

/**
 * The host programs a {@link HostIntegration} runs, such as {@code hc}: a seam, so tests record
 * what would run rather than run it.
 */
public interface HostCommands {

    /** How a command ended: its exit status (-1 when it was killed for its time), and its output, stderr included. */
    record Result(int exit, String output) {
        public boolean ok() {
            return exit == 0;
        }

        /**
         * The last line it printed that says something, for a message about its failure, from the
         * whole output scrubbed: the program can quote a credential.
         */
        public TerminalText lastLine() {
            var last = SecretRedactor.scrubGuest(output).lastFilledLine();
            return last.isBlank() ? TerminalText.literal("(no output)") : TerminalText.guest(last);
        }
    }

    /** Whether {@code command} is an executable on this process's {@code PATH}; looked up, never run. */
    boolean onPath(String command);

    /**
     * Whether {@code file} is an executable file on this host; looked at, never run. For a program
     * whose installer leaves it off the {@code PATH}, as the Rex app for macOS does.
     */
    default boolean executable(java.nio.file.Path file) {
        return false;
    }

    /**
     * Run {@code command} with no stdin, killed after {@code timeout}, and with
     * {@link dev.incusspawn.ssh.SshKeyManager#NO_START_ENV} set, so no ssh it runs starts an instance.
     */
    default Result run(Duration timeout, List<String> command) {
        return run(timeout, command, null);
    }

    /**
     * {@link #run(Duration, List)} in {@code directory}, never the directory isx was started in: a
     * program that reads a file from its working directory, as the Perl tool also named {@code rex}
     * reads {@code ./Rexfile}, then reads only what isx put there. Null runs it where isx runs.
     * Every implementation honours it, so no caller's directory is silently dropped.
     */
    Result run(Duration timeout, List<String> command, java.nio.file.Path directory);

    /** The real host. */
    HostCommands SYSTEM = new SystemHostCommands();
}
