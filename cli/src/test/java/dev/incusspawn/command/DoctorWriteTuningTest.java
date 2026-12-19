package dev.incusspawn.command;

import dev.incusspawn.config.HostWriteTuning;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.RootFile;
import dev.incusspawn.util.SudoPrompt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** {@code isx doctor} checks a Linux host's write tuning and offers its sysctl half (#3370). */
@ExtendWith(IsolatedHome.class)
class DoctorWriteTuningTest {

    private static final Map<String, String> DEFAULTS = Map.of(
            HostWriteTuningCheck.EXPIRE, "3000", HostWriteTuningCheck.WRITEBACK, "500");
    private static final Map<String, String> ISX = Map.of(
            HostWriteTuningCheck.EXPIRE, "60000", HostWriteTuningCheck.WRITEBACK, "3000");
    private static final DoctorCommand.Action NONE = () -> {};

    private SudoPrompt.Runner previous;

    @AfterEach
    void restore() {
        if (previous != null) SudoPrompt.replaceRunner(previous);
    }

    private static DoctorCommand.Finding finding(Map<String, String> live, String conf, boolean offer) {
        return HostWriteTuningCheck.finding(new HostWriteTuningCheck.Host(live, conf), offer, NONE, NONE);
    }

    @Test
    void aHostAtTheKernelsDefaultsIsOfferedTheTuningAsAdvice() {
        var f = finding(DEFAULTS, null, true);
        assertEquals(DoctorCommand.Status.NOTE, f.status());
        assertNotNull(f.remediation().action());
        assertTrue(f.remediation().description().contains(HostWriteTuningCheck.CONF), f.remediation().description());
        // What a yes gives up is said before the question
        assertTrue(String.join(" ", f.remediation().before()).contains("up to 10 minutes"), f.remediation().before().toString());
        assertTrue(String.join(" ", f.remediation().before()).contains("every program on this host"));
    }

    @Test
    void theReportDoesNotRepeatTheOfferThatFollowsIt() {
        var report = DoctorCommand.formatFindings(List.of(finding(DEFAULTS, null, true)));
        assertEquals(1, report.lines().count(), report);
        assertFalse(report.contains(HostWriteTuningCheck.CONF), report);
        // --bundle and --explain offer nothing after it, so there the report keeps the text
        var bundled = DoctorCommand.formatFindings(List.of(finding(DEFAULTS, null, true)), false);
        assertTrue(bundled.contains(HostWriteTuningCheck.CONF), bundled);
    }

    @Test
    void aHostIsxTunedGetsNoFinding() {
        assertNull(finding(ISX, HostWriteTuningCheck.CONTENT, true));
        // The file the migration page has a person write by hand reads the same
        assertNull(finding(ISX, "vm.dirty_expire_centisecs=60000\nvm/dirty_writeback_centisecs = 3000\n", true));
    }

    @Test
    void aHostTunedByHandGetsNoFinding() {
        assertNull(finding(Map.of(HostWriteTuningCheck.EXPIRE, "6000", HostWriteTuningCheck.WRITEBACK, "500"), null, true));
        assertNull(finding(Map.of(HostWriteTuningCheck.EXPIRE, "3000", HostWriteTuningCheck.WRITEBACK, "1500"), null, true));
    }

    @Test
    void aLiveValueThatDiffersFromIsxsFileIsNamedAndNotOfferedAgain() {
        // TLP on battery sets the flusher's interval itself
        var f = finding(Map.of(HostWriteTuningCheck.EXPIRE, "60000", HostWriteTuningCheck.WRITEBACK, "1500"),
                HostWriteTuningCheck.CONTENT, true);
        assertEquals(DoctorCommand.Status.NOTE, f.status());
        assertNull(f.remediation());
        assertTrue(f.detail().contains("vm.dirty_writeback_centisecs is 1500 where " + HostWriteTuningCheck.CONF + " sets 3000"),
                f.detail());
        assertFalse(f.detail().contains("dirty_expire"), f.detail());
    }

    @Test
    void isxsFileNotYetAppliedIsNamedAsSuchNotBlamedOnAnotherProgram() {
        // A yes whose 'sysctl -p' failed leaves the file in place and the kernel's values live
        var f = finding(DEFAULTS, HostWriteTuningCheck.CONTENT, true);
        assertEquals(DoctorCommand.Status.NOTE, f.status());
        assertNull(f.remediation());
        assertTrue(f.detail().contains("not applied"), f.detail());
        assertFalse(f.detail().contains("another program"), f.detail());
    }

    @Test
    void aHostWhoseOfferWasDeclinedGetsNoFinding() {
        assertNull(finding(DEFAULTS, null, false));
    }

    @Test
    void unreadableValuesGetNoFinding() {
        var live = new java.util.HashMap<>(DEFAULTS);
        live.put(HostWriteTuningCheck.WRITEBACK, null);
        assertNull(finding(live, null, true));
    }

    @Test
    void aYesWritesIsxsFileAndAppliesIt() throws Exception {
        var ran = new ArrayList<String>();
        var written = new String[1];
        previous = SudoPrompt.replaceRunner((command, stages, cLocale, merged) -> {
            if (command.contains(RootFile.NAME)) {
                written[0] = Files.readString(RootFile.stagedIn(command));
                ran.add("write " + RootFile.targetOf(command));
            } else {
                ran.add(String.join(" ", command));
            }
            return new SudoPrompt.Ran(0, "");
        });
        var prompts = ScriptedPrompts.lines("y");
        var out = RecordingOutput.during(() -> DoctorCommand.applyOrSuggest(offer(), prompts));

        assertEquals(List.of("write " + HostWriteTuningCheck.CONF,
                "sudo -n sysctl -p " + HostWriteTuningCheck.CONF), ran);
        assertEquals(HostWriteTuningCheck.CONTENT, written[0]);
        assertTrue(out.events().stream().anyMatch(e -> e.msg().equals("Done")), out.events().toString());
        // The trade-off came before the question
        var conversation = prompts.conversation();
        assertTrue(conversation.indexOf(conversation.stream().filter(l -> l.contains("dead battery")).findFirst().orElseThrow())
                < conversation.indexOf(conversation.stream().filter(l -> l.startsWith("? ")).findFirst().orElseThrow()));
        assertTrue(SpawnConfig.load().hostWriteTuning(w -> fail(w)).offer());
    }

    @Test
    void enterWritesNothingAndKeepsTheNo() {
        declines(ScriptedPrompts.lines(""));
    }

    @Test
    void endOfInputWritesNothingAndKeepsTheNo() {
        declines(ScriptedPrompts.lines());
    }

    private void declines(ScriptedPrompts prompts) {
        previous = SudoPrompt.replaceRunner((command, stages, cLocale, merged) -> fail("ran " + command));
        var out = RecordingOutput.during(() -> DoctorCommand.applyOrSuggest(offer(), prompts));

        assertEquals(HostWriteTuning.DECLINED, SpawnConfig.load().hostWriteTuning(w -> fail(w)));
        assertTrue(out.events().stream().anyMatch(e -> e.msg().contains("Delete 'host-write-tuning' from config.yaml")),
                out.events().toString());
        // And the next run does not offer it
        assertNull(finding(DEFAULTS, null, SpawnConfig.load().hostWriteTuning(w -> fail(w)).offer()));
    }

    private static DoctorCommand.Remediation offer() {
        return HostWriteTuningCheck.finding(new HostWriteTuningCheck.Host(DEFAULTS, null), true,
                HostWriteTuningCheck::apply, DoctorCommand::declineWriteTuning).remediation();
    }
}
