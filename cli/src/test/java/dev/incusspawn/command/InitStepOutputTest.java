package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** How {@code isx init} reports its steps: a counter that adds up, and outcomes, not attempts (#906). */
class InitStepOutputTest {

    private static final Pattern COUNTER = Pattern.compile("\\[(\\d+)/(\\d+)(\\+?)]");

    /**
     * What a test step reported, as a terminal splits it: what it did ({@code out}) and its
     * diagnostics and notes ({@code err}), a line each, recorded rather than read off the streams.
     */
    record Reported(String out, String err) {}

    static Reported capture(InitCommand.Step body) {
        var recorded = RecordingOutput.during(body::run);
        var out = new StringBuilder();
        var err = new StringBuilder();
        for (var event : recorded.events()) {
            if (event.msg() != null) (RecordingOutput.onStderr(event.kind()) ? err : out).append(event.text()).append('\n');
        }
        return new Reported(out.toString(), err.toString());
    }

    /** Init with {@code chosen} credentials picked at Credential Setup, and host commands faked. */
    static class FakeInit extends InitCommand {
        int chosen;
        final List<String> commands = new ArrayList<>();
        String failing = "";

        @Override
        List<InitStep> credentialSteps() {
            startStep("Credential Setup");
            return Collections.nCopies(chosen, step(() -> {}));
        }

        @Override
        void installGitRemoteShim() {
        }

        @Override
        int runHostQuiet(String... command) {
            commands.add(String.join(" ", command));
            return List.of(command).contains(failing) ? 1 : 0;
        }
    }

    /** A step that does {@code run} under the header "A step", and plans nothing. */
    static InitCommand.InitStep step(InitCommand.Step run) {
        return new InitCommand.InitStep("a-step", "A step", new String[0], run, InitPlan.Assessment::done);
    }

    private static List<InitCommand.InitStep> steps(InitCommand init, int count) {
        return Collections.nCopies(count, step(() -> {}));
    }

    private static List<int[]> counters(int setup, int chosen, int finish) throws Exception {
        var init = new FakeInit();
        init.chosen = chosen;
        // The step boxes are frames init draws as given
        var out = String.join("\n", RecordingOutput.during(() -> init.runSteps(steps(init, setup), steps(init, finish))).frameLines());
        var counters = new ArrayList<int[]>();
        var matcher = COUNTER.matcher(out);
        while (matcher.find()) {
            counters.add(new int[]{Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
                    matcher.group(3).isEmpty() ? 0 : 1});
        }
        return counters;
    }

    /** Linux's shape: six steps, Credential Setup, then five, the last of them the service. */
    @Test
    void theCounterEndsAtItsTotalWithNoCredentialsChosen() throws Exception {
        var counters = counters(6, 0, 5);
        assertEquals(12, counters.size());
        for (int i = 0; i < counters.size(); i++) {
            assertArrayEquals(new int[]{i + 1, 12, i < 7 ? 1 : 0}, counters.get(i), "step " + (i + 1));
        }
    }

    /**
     * The credentials chosen add to the total from the next step on, and it still ends at [N/N].
     * Until the choice the total reads {@code 8+}, so the jump to 11 never contradicts it (#1441).
     */
    @Test
    void credentialsChosenGrowTheTotalAndItStillAddsUp() throws Exception {
        var counters = counters(2, 3, 5);
        assertEquals(11, counters.size());
        assertArrayEquals(new int[]{1, 8, 1}, counters.get(0), "a setup step: more may follow");
        assertArrayEquals(new int[]{3, 8, 1}, counters.get(2), "Credential Setup, before the choice");
        assertArrayEquals(new int[]{4, 11, 0}, counters.get(3), "the first credential");
        assertArrayEquals(new int[]{11, 11, 0}, counters.getLast());
        for (var counter : counters) assertTrue(counter[0] <= counter[1], counter[0] + "/" + counter[1]);
    }

    @Test
    void aSysctlFileThatCouldNotBeAppliedIsNotReportedAsConfigured(@TempDir Path dir) throws Exception {
        var init = new FakeInit();
        init.failing = "sysctl";
        var conf = dir.resolve("99-incus-spawn.conf");
        var output = capture(() -> init.host().configureHostSysctls(conf));

        assertEquals("sudo sysctl -p " + conf, init.commands.getLast());
        assertFalse(output.out().contains("Configured host sysctls"), output.out());
        assertTrue(output.err().contains("at the next reboot"), output.err());
    }

    @Test
    void aNetworkManagerReloadThatFailedIsNotReportedAsConfigured(@TempDir Path dir) throws Exception {
        var init = new FakeInit();
        init.failing = "nmcli";
        var output = capture(() -> init.host().configureNetworkManager(dir));

        assertEquals("sudo nmcli general reload", init.commands.getLast());
        assertFalse(output.out().contains("Configured NetworkManager"), output.out());
        assertTrue(output.err().contains("at the next reboot"), output.err());
    }

    /** A write that failed is said, rather than the step returning with nothing printed. */
    @Test
    void aNetworkManagerSettingThatCouldNotBeWrittenIsWarned(@TempDir Path dir) throws Exception {
        var init = new FakeInit();
        init.failing = dev.incusspawn.util.RootFile.NAME;
        var output = capture(() -> init.host().configureNetworkManager(dir));

        assertEquals(1, init.commands.size(), init.commands.toString());
        assertTrue(output.err().contains("may take over"), output.err());
        assertTrue(output.err().contains(dir.resolve("99-unmanaged-veth.conf").toString()), output.err());
    }

    /** The btrfs sudoers rule's write that failed is said, with the file, rather than the step ending with nothing said. */
    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.MAC)
    void aSudoersRuleThatCouldNotBeWrittenIsWarned(@TempDir Path dir) throws Exception {
        var init = new FakeInit() {
            @Override Path hostFile(String path) { return dir.resolve(path.substring(1)); }
        };
        init.incus = org.mockito.Mockito.mock(dev.incusspawn.incus.IncusClient.class);
        org.mockito.Mockito.when(init.incus.probeCowPool()).thenReturn(new dev.incusspawn.incus.IncusClient.CowPoolProbe(true, "cow", "btrfs"));
        init.failing = dev.incusspawn.util.RootFile.NAME;
        var output = capture(() -> init.host().configureBtrfsUsageAccess());

        assertTrue(init.commands.getLast().contains(dev.incusspawn.util.RootFile.NAME), init.commands.toString());
        assertTrue(output.err().contains("without shared data"), output.err());
        assertTrue(output.err().contains("/etc/sudoers.d/incus-spawn-btrfs"), output.err());
    }

    /** Init whose host files are under {@code dir}, recording what each root write would put where. */
    static class SubidInit extends FakeInit {
        final Path dir;
        final java.util.Map<String, String> written = new java.util.LinkedHashMap<>();

        SubidInit(Path dir) throws java.io.IOException {
            this.dir = dir;
            java.nio.file.Files.createDirectories(dir.resolve("etc"));
            for (var f : List.of("etc/subuid", "etc/subgid")) java.nio.file.Files.writeString(dir.resolve(f), "user:100000:65536\n");
        }

        @Override Path hostFile(String path) { return dir.resolve(path.substring(1)); }

        @Override
        int runHostQuiet(String... command) {
            var args = List.of(command);
            if (args.contains(dev.incusspawn.util.RootFile.NAME)) {
                try {
                    var target = dev.incusspawn.util.RootFile.targetOf(args);
                    var content = java.nio.file.Files.readString(dev.incusspawn.util.RootFile.stagedIn(args));
                    written.put(target + " " + String.join(" ", args.subList(args.size() - 3, args.size())), content);
                    // As root's write would leave it, for the next entry's read
                    if (!List.of(command).contains(failing)) java.nio.file.Files.writeString(hostFile(target), content);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return super.runHostQuiet(command);
        }

        @Override
        int runShown(String... command) {
            commands.add(String.join(" ", command));
            return 0;
        }
    }

    /** The user ID files are written whole by root, renamed into place with their owner and mode kept (#3114). */
    @Test
    void theUserIdFilesAreRenamedIntoPlaceByRootKeepingTheirMode(@TempDir Path dir) throws Exception {
        var init = new SubidInit(dir);
        var output = capture(() -> init.host().configureSubuidSubgid());

        var expected = "user:100000:65536\n" + String.join("", HostSetup.SUBID_ENTRIES.stream().map(e -> e[0] + "\n").toList());
        assertEquals(java.util.Map.of("/etc/subuid 0600 keep -", expected, "/etc/subgid 0600 keep -", expected), init.written);
        assertEquals("sudo systemctl restart incus", init.commands.getLast());
        assertEquals("", output.err());
    }

    /** A user ID file root could not write is warned about with its name, and Incus is not restarted for it. */
    @Test
    void aUserIdFileThatCouldNotBeWrittenIsWarned(@TempDir Path dir) throws Exception {
        var init = new SubidInit(dir);
        init.failing = dev.incusspawn.util.RootFile.NAME;
        var output = capture(() -> init.host().configureSubuidSubgid());

        assertTrue(output.err().contains("isx could not write /etc/subuid."), output.err());
        assertTrue(output.err().contains("isx could not write /etc/subgid."), output.err());
        assertFalse(init.commands.contains("sudo systemctl restart incus"), init.commands.toString());
    }

    /** firewall-cmd warns on stderr and exits 0 when it removes a rule that is not there. */
    @Test
    void aHostCommandThatSucceedsPrintsNothing() throws Exception {
        var recorded = RecordingOutput.during(() -> assertEquals(0, new InitCommand().runHostQuiet("sh", "-c",
                "echo \"Warning: NOT_ENABLED: rule is not in 'ipv4:nat:PREROUTING'\" >&2; echo done")));
        assertEquals(List.of(), recorded.events());
    }

    @Test
    void aHostCommandThatFailsShowsItsOutput() throws Exception {
        var recorded = RecordingOutput.during(() -> assertEquals(3, new InitCommand().runHostQuiet("sh", "-c",
                "echo 'trying'; echo 'sysctl: permission denied' >&2; exit 3")));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.NOTE, "trying"),
                new RecordingOutput.Event(RecordingOutput.Kind.NOTE, "sysctl: permission denied")), recorded.events());
    }

    private static InitCommand.InitStep plumbing(String id, InitCommand.Step run) {
        return new InitCommand.InitStep(id, "Plumbing " + id, new String[]{"What " + id + " does."}, run, InitPlan.Assessment::done);
    }

    /** Plumbing shows a line each and no header, hint or counter; a step that asks keeps all three (#2406). */
    @Test
    void plumbingIsOneBlockAndAStepThatAsksKeepsItsHeader() throws Exception {
        var init = new FakeInit();
        var recorded = RecordingOutput.during(() -> init.runSteps(
                List.of(plumbing("subids", () -> BuildOutput.step("Mappings set")), plumbing("firewall", () -> {})),
                List.of(step(() -> {}))));
        var frames = String.join("\n", recorded.frameLines());
        assertFalse(frames.contains("Plumbing"), frames);
        assertFalse(frames.contains("What subids does"), frames);
        var lines = recorded.events().stream().filter(e -> e.msg() != null).map(RecordingOutput.Event::msg).toList();
        assertTrue(lines.contains("Mappings set"), lines.toString());
        // Credential Setup and the last step: the two that are numbered
        assertTrue(frames.contains("[1/2+]") && frames.contains("[2/2]"), frames);
    }

    @Test
    void aFailingPlumbingStepShowsItsHintWithItsError() {
        var init = new FakeInit();
        var failure = new IllegalStateException("boom");
        var recorded = RecordingOutput.during(() -> {
            var thrown = assertThrows(IllegalStateException.class, () -> init.begin(plumbing("firewall", () -> {
                throw failure;
            })));
            assertSame(failure, thrown);
        });
        var text = recorded.events().stream().map(e -> e.msg() + " " + e.details()).toList().toString();
        assertTrue(text.contains("Plumbing firewall failed") && text.contains("What firewall does."), text);
    }

    /** A plumbing step that asks a confirmation shows its header and hint above it, once (#2406). */
    @Test
    void aPlumbingStepThatAsksShowsItsHeaderAndHintFirst() throws Exception {
        var init = new FakeInit() {
            final Prompts scripted = ScriptedPrompts.lines("y", "y");

            @Override
            Prompts prompts() {
                return announcing(scripted);
            }
        };
        var recorded = RecordingOutput.during(() -> init.runSteps(
                List.of(plumbing("subids", () -> {
                    assertTrue(BaseCommand.askYesNo(init.prompts(), "Replace it?", false));
                    assertTrue(BaseCommand.askYesNo(init.prompts(), "And again?", false));
                }), plumbing("firewall", () -> {})),
                List.of()));
        var frames = String.join("\n", recorded.frameLines());
        assertEquals(1, frames.split("Plumbing subids", -1).length - 1, frames);
        assertTrue(frames.contains("What subids does."), frames);
        assertFalse(frames.contains("Plumbing firewall"), frames);
    }
}
