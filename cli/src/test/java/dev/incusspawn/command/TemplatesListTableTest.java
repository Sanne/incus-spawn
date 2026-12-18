package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.aesh.command.CommandResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx templates list} shows each template's build status, build age and description (#1441),
 * and {@code --built}/{@code --unbuilt} filter across table and machine formats.
 */
@ExtendWith(IsolatedHome.class)
class TemplatesListTableTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 5, 12, 0, 0);

    private static Map<String, ImageDef> sampleDefs() throws Exception {
        var defs = new LinkedHashMap<String, ImageDef>();
        var minimal = ImageDef.parseYaml("name: tpl-minimal\ndescription: The base OS\n");
        minimal.setSource("built-in");
        defs.put("tpl-minimal", minimal);
        var dev = ImageDef.parseYaml("name: tpl-dev\nparent: tpl-minimal\ndescription: Dev tools\n");
        dev.setSource("built-in");
        defs.put("tpl-dev", dev);
        return defs;
    }

    private static String table(List<TemplateStaleness.Built> built, boolean verbose) throws Exception {
        var bytes = new ByteArrayOutputStream();
        TemplatesCommand.ListSub.printTable(new PrintStream(bytes, true, StandardCharsets.UTF_8),
                sampleDefs(), built, verbose, NOW);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void theDefaultTableShowsStatusBuiltAgeAndDescription() throws Exception {
        var built = List.of(new TemplateStaleness.Built("tpl-minimal", "2026-10-05T10:00:00", "1.4.0", "", MachineType.CONTAINER));
        assertEquals(List.of(
                "NAME         STATUS     BUILT   DESCRIPTION",
                "tpl-minimal  built      2h ago  The base OS",
                "tpl-dev      not built  -       Dev tools"), table(built, false).lines().toList());
    }

    @Test
    void verboseAddsTheSource() throws Exception {
        var built = List.of(new TemplateStaleness.Built("tpl-minimal", "2026-10-05T10:00:00", "1.4.0", "", MachineType.CONTAINER));
        var lines = table(built, true).lines().toList();
        assertEquals(3, lines.size(), lines.toString());
        assertTrue(lines.getFirst().matches("NAME +STATUS +BUILT +SOURCE +DESCRIPTION"), lines.getFirst());
        assertTrue(lines.get(2).matches("tpl-dev +not built +- +built-in +Dev tools"), lines.get(2));
    }

    @Test
    void builtColumnIsOmittedWhenNoListedTemplateIsBuilt() throws Exception {
        assertEquals(List.of(
                "NAME         STATUS     DESCRIPTION",
                "tpl-minimal  not built  The base OS",
                "tpl-dev      not built  Dev tools"), table(List.of(), false).lines().toList());
    }

    @Test
    void unknownStatusIsShownWhenIncusCouldNotBeReached() throws Exception {
        assertEquals(List.of(
                "NAME         STATUS   DESCRIPTION",
                "tpl-minimal  unknown  The base OS",
                "tpl-dev      unknown  Dev tools"), table(null, false).lines().toList());
    }

    @Test
    void recordsFilterBuiltAndUnbuiltTemplates() throws Exception {
        var defs = sampleDefs();
        var built = List.of(new TemplateStaleness.Built("tpl-minimal", "2026-10-05T10:00:00", "1.4.0", "", MachineType.CONTAINER));

        var onlyBuilt = TemplatesCommand.ListSub.records(defs, built, true, false, Map::of, "1.4.0", ZoneOffset.UTC);
        assertEquals(List.of("tpl-minimal"), onlyBuilt.stream().map(r -> r.get("name")).toList());

        var onlyUnbuilt = TemplatesCommand.ListSub.records(defs, built, false, true, Map::of, "1.4.0", ZoneOffset.UTC);
        assertEquals(List.of("tpl-dev"), onlyUnbuilt.stream().map(r -> r.get("name")).toList());
    }

    @Test
    void commandFiltersBuiltAndUnbuiltAgainstIncus() throws Exception {
        var daemon = new FakeIncusDaemon().container("tpl-minimal", Map.of(
                Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.CREATED, "2026-10-05T10:00:00"));

        var builtCmd = new TemplatesCommand.ListSub();
        builtCmd.incus = daemon::client;
        builtCmd.builtOnly = true;
        builtCmd.format = "plain";
        var builtOut = runCommand(builtCmd);
        var builtNames = builtOut.lines().map(l -> l.split("\t")[0]).toList();
        assertEquals(List.of("tpl-minimal"), builtNames);

        var unbuiltCmd = new TemplatesCommand.ListSub();
        unbuiltCmd.incus = daemon::client;
        unbuiltCmd.unbuiltOnly = true;
        unbuiltCmd.format = "plain";
        var unbuiltOut = runCommand(unbuiltCmd);
        var unbuiltNames = unbuiltOut.lines().map(l -> l.split("\t")[0]).toList();
        assertFalse(unbuiltNames.contains("tpl-minimal"));
        assertTrue(unbuiltNames.contains("tpl-dev"));
    }

    @Test
    void builtAndUnbuiltFailClosedWhenIncusCannotBeReached() throws Exception {
        var cmd = new TemplatesCommand.ListSub();
        cmd.incus = () -> { throw new IncusException("daemon unreachable"); };
        cmd.builtOnly = true;
        cmd.format = "json";

        var result = new CommandResult[1];
        var recorded = RecordingOutput.during(() -> {
            try {
                result[0] = cmd.doExecute();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertEquals(1, result[0].getResultValue());
        assertEquals(List.of(), recorded.events(RecordingOutput.Kind.RESULT));
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.getFirst().msg().contains("Could not read which templates are built"), errors.getFirst().msg());
    }

    @Test
    void builtAndUnbuiltAreMutuallyExclusive() {
        var cmd = new TemplatesCommand.ListSub();
        cmd.builtOnly = true;
        cmd.unbuiltOnly = true;
        assertThrows(IllegalArgumentException.class, cmd::doExecute);
    }

    private static String runCommand(TemplatesCommand.ListSub cmd) throws Exception {
        var recorded = new RecordingOutput();
        try (var ignored = BuildOutput.bind(recorded)) {
            assertEquals(CommandResult.SUCCESS, cmd.doExecute());
        }
        return String.join("\n", recorded.events(RecordingOutput.Kind.RESULT).stream()
                .map(RecordingOutput.Event::msg).toList());
    }
}
