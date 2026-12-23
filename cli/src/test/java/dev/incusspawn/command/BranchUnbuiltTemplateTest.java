package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx branch --from <template>} distinguishes an unbuilt template definition from an
 * unknown name, offers to build it first at a terminal, and fails fast otherwise.
 */
@ExtendWith(IsolatedHome.class)
class BranchUnbuiltTemplateTest {

    private static ImageDef defined(String name) {
        var def = new ImageDef();
        def.setName(name);
        return def;
    }

    private static final class TestBranchCommand extends BranchCommand {
        Prompts testPrompts;
        Map<String, ImageDef> defs = Map.of("tpl-quarkus", defined("tpl-quarkus"));
        final List<String> built = new ArrayList<>();
        java.util.function.Predicate<String> onBuild = template -> false;

        @Override
        Prompts prompts() {
            return testPrompts;
        }

        @Override
        Map<String, ImageDef> loadDefinitions(dev.incusspawn.config.SpawnConfig settings) {
            return defs;
        }

        @Override
        boolean buildTemplate(String template) {
            built.add(template);
            return onBuild.test(template);
        }
    }

    private static TestBranchCommand command(FakeIncusDaemon daemon, String name, String source) {
        var cmd = new TestBranchCommand();
        cmd.incus = daemon.client();
        cmd.name = name;
        cmd.source = source;
        cmd.noStart = true;
        cmd.airgap = true;
        return cmd;
    }

    @Test
    void offersToBuildUnbuiltTemplateAndThenBranches() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "q1", "tpl-quarkus");
        var prompts = ScriptedPrompts.lines(""); // Enter accepts the (Y/n) default
        cmd.testPrompts = prompts;
        var exclusiveLockAvailableDuringBuild = new AtomicBoolean();
        cmd.onBuild = template -> {
            // The shared read lock must be released before BuildCommand runs its exclusive swap.
            var lockFile = Environment.lockDir().resolve("templates").resolve(template + ".lock");
            try (var ignored = HostLock.acquire(lockFile, "test exclusive swap", msg -> {}, Duration.ZERO)) {
                exclusiveLockAvailableDuringBuild.set(true);
            }
            daemon.container(template, Map.of(Metadata.TYPE, Metadata.TYPE_BASE));
            return true;
        };

        var created = new BranchCommand.Created[1];
        RecordingOutput.during(() -> created[0] = cmd.create("tpl-quarkus"));

        assertNotNull(created[0]);
        assertEquals(List.of("tpl-quarkus"), cmd.built);
        assertTrue(exclusiveLockAvailableDuringBuild.get(),
                "TemplateLock.reading must be released before invoking BuildCommand");
        assertTrue(daemon.client().exists("q1"));
        assertEquals(List.of(
                "Template 'tpl-quarkus' is not built yet.",
                "? Build 'tpl-quarkus' first and branch 'q1' from it? (Y/n): "),
                prompts.conversation());
    }

    @Test
    void decliningBuildLeavesTemplateUnbuiltAndSaysHowToBuildIt() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "q1", "tpl-quarkus");
        cmd.testPrompts = ScriptedPrompts.lines("n");

        var created = new BranchCommand.Created[1];
        var recorded = RecordingOutput.during(() -> created[0] = cmd.create("tpl-quarkus"));

        assertNull(created[0]);
        assertTrue(cmd.built.isEmpty());
        assertTrue(recorded.events(RecordingOutput.Kind.ERROR).isEmpty());
        assertTrue(recorded.events(RecordingOutput.Kind.STEP).stream()
                .anyMatch(e -> e.msg().contains("isx build tpl-quarkus")),
                () -> recorded.events(RecordingOutput.Kind.STEP).toString());
    }

    @Test
    void existingTargetNameFailsBeforePromptingToBuild() {
        var daemon = new FakeIncusDaemon().container("q1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));
        var cmd = command(daemon, "q1", "tpl-quarkus");
        var prompts = ScriptedPrompts.lines("y");
        cmd.testPrompts = prompts;

        var created = new BranchCommand.Created[1];
        var recorded = RecordingOutput.during(() -> created[0] = cmd.create("tpl-quarkus"));

        assertNull(created[0]);
        assertTrue(cmd.built.isEmpty());
        assertTrue(prompts.conversation().isEmpty());
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size(), errors.toString());
        assertEquals("an instance named 'q1' already exists.", errors.getFirst().msg());
    }

    /** A name Incus refuses costs a person no template build before they hear of it (#3163). */
    @Test
    void aTargetNameIncusRefusesFailsBeforePromptingToBuild() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "my_box", "tpl-quarkus");
        var prompts = ScriptedPrompts.lines("y");
        cmd.testPrompts = prompts;

        var recorded = RecordingOutput.during(() -> assertNull(cmd.create("tpl-quarkus")));

        assertTrue(cmd.built.isEmpty(), cmd.built.toString());
        assertTrue(prompts.conversation().isEmpty());
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.getFirst().msg().startsWith("'my_box' is not an instance name ("), errors.toString());
    }

    @Test
    void withoutTerminalRefusesUnbuiltTemplateWithBuildHint() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "q1", "tpl-quarkus");
        cmd.testPrompts = null;

        var recorded = RecordingOutput.during(() -> assertNull(cmd.create("tpl-quarkus")));

        assertTrue(cmd.built.isEmpty());
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size(), errors.toString());
        assertEquals("template 'tpl-quarkus' is not built yet.", errors.getFirst().msg());
        assertEquals(List.of("Run 'isx build tpl-quarkus' to build it first."), errors.getFirst().details());
    }

    @Test
    void withFormatOrOwnerRefusesUnbuiltTemplateWithoutPrompting() {
        var daemon = new FakeIncusDaemon();
        for (var mode : List.of("format", "owner")) {
            var cmd = command(daemon, "q1", "tpl-quarkus");
            var prompts = ScriptedPrompts.lines("y");
            cmd.testPrompts = prompts;
            if ("format".equals(mode)) cmd.format = "json";
            else cmd.owner = "orca";

            var recorded = RecordingOutput.during(() -> assertNull(cmd.create("tpl-quarkus")));

            assertTrue(cmd.built.isEmpty(), mode);
            assertTrue(prompts.conversation().isEmpty(), mode);
            var errors = recorded.events(RecordingOutput.Kind.ERROR);
            assertEquals(1, errors.size(), mode + ": " + errors);
            assertEquals("template 'tpl-quarkus' is not built yet.", errors.getFirst().msg());
        }
    }

    @Test
    void failedBuildDoesNotRetryOrPrintDuplicateError() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "q1", "tpl-quarkus");
        cmd.testPrompts = ScriptedPrompts.lines("y");
        cmd.onBuild = template -> false;

        var recorded = RecordingOutput.during(() -> assertNull(cmd.create("tpl-quarkus")));

        assertEquals(List.of("tpl-quarkus"), cmd.built);
        assertTrue(recorded.events(RecordingOutput.Kind.ERROR).isEmpty());
    }

    @Test
    void buildThatLeavesTemplateAbsentDoesNotLoop() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "q1", "tpl-quarkus");
        cmd.testPrompts = ScriptedPrompts.lines("y");
        cmd.onBuild = template -> true; // e.g. build exited 0 after cancelling an ancestor rebuild

        var recorded = RecordingOutput.during(() -> assertNull(cmd.create("tpl-quarkus")));

        assertEquals(List.of("tpl-quarkus"), cmd.built);
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size(), errors.toString());
        assertEquals("template 'tpl-quarkus' is not built yet.", errors.getFirst().msg());
    }

    @Test
    void eofAtPromptDeclinesWithoutBuilding() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "q1", "tpl-quarkus");
        cmd.testPrompts = new ScriptedPrompts(); // immediate EOF

        var recorded = RecordingOutput.during(() -> assertNull(cmd.create("tpl-quarkus")));

        assertTrue(cmd.built.isEmpty());
        assertTrue(recorded.events(RecordingOutput.Kind.ERROR).isEmpty());
    }

    @Test
    void unknownSourcePointsToListAndTemplates() {
        var daemon = new FakeIncusDaemon();
        var cmd = command(daemon, "q1", "no-such-template");
        cmd.testPrompts = ScriptedPrompts.lines("y");

        var recorded = RecordingOutput.during(() -> assertNull(cmd.create("no-such-template")));

        assertTrue(cmd.built.isEmpty());
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size(), errors.toString());
        assertEquals("no template or instance named 'no-such-template' found to branch from.", errors.getFirst().msg());
        assertEquals(List.of("Run 'isx list' to see available instances, or 'isx templates' to see templates."),
                errors.getFirst().details());
    }
}
