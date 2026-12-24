package dev.incusspawn.command;

import dev.incusspawn.Platform;
import dev.incusspawn.config.VmConfig;
import dev.incusspawn.util.MemorySize;
import dev.incusspawn.vm.VmManager;

/**
 * The first run's question on a Mac (#3572): how much memory the VM gets that all instances
 * share. Enter takes isx's default and writes nothing, so a later default still reaches that
 * person; a typed size is {@code vm.memory} in config.yaml.
 */
final class VmMemoryStep {

    /** How to change the size once the VM runs, for a person who is not asked, or who just answered. */
    static final String CHANGE_LATER = "To change it, set vm.memory in config.yaml, then run 'isx vm restart'.";

    private VmMemoryStep() {}

    /** The memory the VM gets with no setting, on a computer with {@code hostBytes} of RAM. */
    static long defaultBytes(long hostBytes) {
        return VmManager.memoryMiB(null, hostBytes, w -> {}) * MemorySize.MIB;
    }

    /**
     * Asks until the answer is Enter, end of input or a size this computer can give, which is
     * saved.
     *
     * @return the memory the VM gets, in bytes
     */
    static long ask(Prompts prompts, long hostBytes) {
        var standard = defaultBytes(hostBytes);
        var shown = MemorySize.shown(standard);
        // Half the RAM, so the example is a size this computer can give
        var example = MemorySize.wholeGib(hostBytes / 2);
        prompts.say("How much memory may the VM use? " + InitCommand.capitalized(Platform.thisComputer()) + " has "
                + MemorySize.shown(hostBytes) + ".");
        prompts.say("Type a size such as " + example + ", or a share such as 50%.");
        prompts.say("");
        while (true) {
            var answer = prompts.ask("Memory [" + shown + "]: ");
            // The size in the brackets, typed back, is Enter: it may hold a decimal, which the setting does not take
            if (answer == null || answer.isBlank() || compact(answer).equalsIgnoreCase(compact(shown))) {
                Lines.step(CHANGE_LATER);
                return standard;
            }
            var typed = answer.strip();
            var problem = problem(typed, hostBytes, example);
            if (problem != null) {
                for (var line : Lines.wrap(problem)) prompts.say(line);
                continue;
            }
            // Read again: the file can change while the question waits
            var config = InitCommand.firstRunConfig();
            config.useVm(new VmConfig(typed));
            config.save();
            Lines.step(CHANGE_LATER);
            return VmManager.memoryMiB(typed, hostBytes, w -> {}) * MemorySize.MIB;
        }
    }

    /** Why the VM cannot get {@code typed}, or null when it can. */
    private static String problem(String typed, long hostBytes, String example) {
        if (!VmConfig.isSize(typed)) {
            return "That is not a size isx can read. Type a whole number and its unit, such as " + example
                    + ", or a share such as 50%.";
        }
        var bytes = MemorySize.ofLimit(typed, hostBytes);
        var least = VmManager.MIN_MEMORY_MIB * MemorySize.MIB;
        if (bytes < least) return "The VM needs at least " + MemorySize.shown(least) + ".";
        if (bytes > hostBytes) return InitCommand.capitalized(Platform.thisComputer()) + " has only " + MemorySize.shown(hostBytes) + ".";
        return null;
    }

    private static String compact(String size) {
        return size.replace(" ", "");
    }
}
