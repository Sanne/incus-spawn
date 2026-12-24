package dev.incusspawn.command;

import dev.incusspawn.lifecycle.InstanceLifecycle.AccountChange;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What {@code isx account set} and {@code unset} report when they are not told what to change (#1703). */
class AccountCommandOutputTest {

    private static List<RecordingOutput.Event> errors(BaseCommand command) {
        var recorded = RecordingOutput.during(() -> assertEquals(1, command.execute(null).getResultValue()));
        return recorded.events(RecordingOutput.Kind.ERROR);
    }

    /** One error with its usage under it, which the TUI's log and a recorder keep, not loose lines on stderr. */
    @Test
    void aSetWithoutASelectionIsAnErrorWithItsUsage() {
        var set = new AccountCommand.Set();
        set.args = List.of("my-box");
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "name an instance and at least one <namespace>=<account>.",
                "Usage: isx account set <instance> <namespace>=<account> ...",
                "Example: isx account set my-box claude=work")), errors(set));
    }

    @Test
    void anUnsetWithoutANamespaceIsAnErrorWithItsUsage() {
        var unset = new AccountCommand.Unset();
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "name an instance and at least one namespace.",
                "Usage: isx account unset <instance> <namespace> ...",
                "Example: isx account unset my-box claude")), errors(unset));
    }

    private static List<RecordingOutput.Event> effect(Set<String> changed, List<String> restarts,
                                                      Map<String, String> atStart, boolean stopped) {
        return RecordingOutput.during(() -> AccountCommand.whenItTakesEffect(changed,
                new AccountChange(Map.of(), restarts, atStart, stopped))).events();
    }

    private static RecordingOutput.Event event(RecordingOutput.Kind kind, String text) {
        return new RecordingOutput.Event(kind, text);
    }

    @Test
    void aLiveChangeNeedsNoRestart() {
        assertEquals(List.of(event(RecordingOutput.Kind.STEP,
                "Takes effect on the instance's next request; nothing inside it needs restarting.")),
                effect(Set.of("github"), List.of(), Map.of(), false));
    }

    /** Never beside the next-request promise, which sent people back to Codex too early (#3348). */
    @Test
    void aChangeThatWaitsForAStartIsNotPromisedForTheNextRequest() {
        assertEquals(List.of(event(RecordingOutput.Kind.WARN, "stop and start")),
                effect(Set.of("openai"), List.of(), Map.of("openai", "stop and start"), false));
        assertEquals(List.of(event(RecordingOutput.Kind.STEP, "when it starts")),
                effect(Set.of("openai"), List.of(), Map.of("openai", "when it starts"), true));
    }

    @Test
    void anotherAccountOfTheSameChangeKeepsItsNextRequest() {
        assertEquals(List.of(
                event(RecordingOutput.Kind.STEP, "The other accounts take effect on the instance's next request."),
                event(RecordingOutput.Kind.WARN, "stop and start")),
                effect(Set.of("openai", "github"), List.of(), Map.of("openai", "stop and start"), false));
    }
}
