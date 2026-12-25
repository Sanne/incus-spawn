package dev.incusspawn.tool;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** A {@code files:} entry with {@code mode:} gives the file it writes those permission bits (#3287). */
class FileModeTest {

    private static final String CONTAINER = "test-container";
    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");

    @Test
    void theFileIsWrittenOwnedAndThenGivenItsMode() {
        var incus = mock(IncusClient.class);
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.CONTAINER);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var file = new ToolDef.FileEntry();
        file.setPath("/usr/local/bin/${param_name}");
        file.setContent("#!/bin/sh\nexec java \"$@\"\n");
        file.setOwner("root:root");
        file.setMode("0755");
        var def = new ToolDef();
        def.setName("launcher");
        def.setFiles(List.of(file));

        new YamlToolSetup(def).install(Container.forBuildSteps(incus, CONTAINER), Map.of("name", "qraven"));

        verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), argThat((String script) -> {
            int write = script.indexOf("cat > '/usr/local/bin/qraven'");
            int own = script.indexOf(Container.chownScript("/usr/local/bin/qraven", "root:root"));
            int mode = script.indexOf("chmod -- '0755' '/usr/local/bin/qraven'");
            return script.startsWith("set -e\n") && write >= 0 && own > write && mode > own;
        }));
    }

    @Test
    void withoutAModeNoChmodRuns() {
        var incus = mock(IncusClient.class);
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.CONTAINER);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        var file = new ToolDef.FileEntry();
        file.setPath("/etc/x");
        file.setContent("y");
        var def = new ToolDef();
        def.setName("t");
        def.setFiles(List.of(file));

        new YamlToolSetup(def).install(Container.forBuildSteps(incus, CONTAINER), Map.of());

        verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"),
                argThat((String script) -> script.contains("cat > '/etc/x'") && !script.contains("chmod")));
    }

    @Test
    void threeOrFourOctalDigitsLoadQuotedOrNot() throws IOException {
        for (var mode : List.of("0755", "\"0755\"", "644", "'0600'")) {
            var def = def(mode, "");
            assertNull(ToolDefValidator.refusal(def), mode);
            var errors = new java.util.ArrayList<String>();
            var warnings = new java.util.ArrayList<String>();
            ToolDefValidator.validateDef(def, errors, warnings);
            assertEquals(List.of(), errors, mode);
            assertEquals(List.of(), warnings, "mode is a known key");
        }
        assertEquals("0755", def("0755", "").getFiles().getFirst().getMode(), "unquoted, its text is kept, not read as a number");
    }

    @Test
    void aModeThatIsNotThreeOctalDigitsIsRefused() throws IOException {
        for (var mode : List.of("rwx", "0o755", "0758", "75", "00755", "u+x")) {
            assertEquals("files entry '/usr/local/bin/x' in 't' has mode '" + mode
                            + "'; a mode is three octal digits, such as '0755', without the setuid, setgid or sticky bit",
                    ToolDefValidator.refusal(def(mode, "")), mode);
        }
    }

    @Test
    void theSetuidSetgidAndStickyBitsAreRefused() throws IOException {
        for (var mode : List.of("4755", "2755", "1777", "6755")) {
            assertNotNull(ToolDefValidator.refusal(def(mode, "")), mode);
        }
    }

    @Test
    void aMergedFileKeepsItsMode() throws IOException {
        assertEquals("files entry '/usr/local/bin/x' in 't' sets a mode and merges JSON; a merged file keeps the mode it has",
                ToolDefValidator.refusal(def("0644", "\n    merge: json")));
    }

    @Test
    void modeIsPartOfTheFingerprintOnlyWhenSet() {
        var file = new ToolDef.FileEntry();
        file.setPath("/etc/a");
        file.setContent("b");
        var def = new ToolDef();
        def.setName("t");
        def.setFiles(List.of(file));
        // A tool without mode: keeps the fingerprint it had before the key existed
        assertEquals(ToolDef.sha256hex("file=/etc/a,b,null\n"), def.contentFingerprint());

        var withMode = new ToolDef.FileEntry();
        withMode.setPath("/etc/a");
        withMode.setContent("b");
        withMode.setMode("0755");
        var executable = new ToolDef();
        executable.setName("t");
        executable.setFiles(List.of(withMode));
        assertEquals(ToolDef.sha256hex("file=/etc/a,b,null,mode=0755\n"), executable.contentFingerprint());
    }

    private static ToolDef def(String mode, String more) throws IOException {
        var yaml = """
                name: t
                files:
                  - path: /usr/local/bin/x
                    content: "{}"
                    mode: %s%s
                """.formatted(mode, more);
        return ToolDef.loadFromStream(new ByteArrayInputStream(yaml.getBytes()));
    }
}
