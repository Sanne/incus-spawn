package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import org.aesh.AeshRuntimeRunner;
import org.aesh.command.Command;
import org.aesh.command.impl.LazyHelp;
import org.aesh.command.invocation.CommandInvocation;

/**
 * Where isx takes what aesh prints or renders, coloured only where {@link BuildOutput#ansi()} allows
 * it (#3648). aesh colours by default and by rules of its own, so {@code AnsiEscapeGateTest} fails
 * any other class that asks it for a runner or for help.
 */
public final class Aesh {

    private Aesh() {}

    /**
     * What runs a command line. It prints usage errors on stderr itself, without colour wherever isx
     * writes none, even under {@code FORCE_COLOR}.
     */
    public static AeshRuntimeRunner runner() {
        return AeshRuntimeRunner.builder()
                .ansiMode(BuildOutput.ansi() ? AeshRuntimeRunner.AnsiMode.AUTO : AeshRuntimeRunner.AnsiMode.OFF);
    }

    /** The help {@code args} ask of {@code top} or of a command under it, or null when they ask for none. */
    public static String help(Class<? extends Command> top, String[] args) {
        return LazyHelp.render(top, args, BuildOutput.ansi());
    }

    /** The help of the command {@code invocation} runs, which aesh colours whatever its runner's mode. */
    static String help(CommandInvocation invocation) {
        var help = invocation.getHelpInfo();
        return BuildOutput.ansi() ? help : BuildOutput.stripAnsi(help);
    }
}
