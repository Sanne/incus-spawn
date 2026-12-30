package dev.incusspawn.command;

import dev.incusspawn.tool.VscodeProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(IsolatedHome.class)
class WslBridgeTest {
    @TempDir Path appData;
    private static final String WINDOWS = "C:\\Users\\Test User\\AppData\\Local\\incus-spawn\\Fedora";
    private static final String SSH = WINDOWS + "\\wsl-ssh.cmd";

    @Test
    void accountsInOneDistributionGetIndependentScriptsAndSettings() throws Exception {
        var root = appData.resolve(VscodeProfile.accountDirectory("Fedora", "dev"));
        var other = appData.resolve(VscodeProfile.accountDirectory("Fedora", "Dev"));
        assertNotEquals(root.toString().toLowerCase(java.util.Locale.ROOT), other.toString().toLowerCase(java.util.Locale.ROOT));
        Files.createDirectories(root);
        var windowsRoot = WINDOWS + "\\accounts\\" + root.getFileName();
        assertEquals(windowsRoot + "\\vscode", SetupCommand.installBridge("Fedora", "dev", root, windowsRoot));
        assertTrue(Files.readString(root.resolve("wsl-ssh.cmd")).contains("wsl.exe -d Fedora -u dev"));
        assertTrue(Files.readString(root.resolve("vscode/User/settings.json"))
                .contains((windowsRoot + "\\wsl-ssh.cmd").replace("\\", "\\\\")));
    }

    @Test
    void distributionWithSpacesIsOneArgument() throws Exception {
        SetupCommand.installBridge("Fedora Dev", "dev", appData, WINDOWS);
        assertTrue(Files.readString(appData.resolve("wsl-ssh.cmd")).contains("wsl.exe -d \"Fedora Dev\" -u dev --cd"));
    }

    @Test
    void settingsRepairPreservesCommentsFormattingAndNestedKeys() throws Exception {
        var dir = Files.createDirectories(appData.resolve("vscode/User"));
        var file = dir.resolve("settings.json");
        var original = """
                {
                    /* a comment about "remote.SSH.path" */
                    "[java]": { "remote.SSH.path": "nested", "words": ["}", "https://a"] },
                    "remote.SSH.path" /* path */ : "outdated", // keep this comment
                    "editor.fontSize": 18,
                }
                """.replace("\n", "\r\n");
        Files.writeString(file, original);
        var expected = original.replace("outdated", SSH.replace("\\", "\\\\"));
        SetupCommand.installBridge("Fedora", "dev", appData, WINDOWS);
        assertEquals(expected, Files.readString(file));
        SetupCommand.installBridge("Fedora", "dev", appData, WINDOWS);
        assertEquals(expected, Files.readString(file));
    }

    @Test
    void setupAddsMissingPathAndRetainsOtherUserSettings() throws Exception {
        var original = "\uFEFF{\r\n// Font size\r\n\"editor.fontSize\": 18,\r\n}";
        var settings = appData.resolve("settings.json");
        Files.writeString(settings, original);
        VscodeSettings.setSshPath(settings, SSH);
        assertEquals(original.replace("{", "{\r\n  \"remote.SSH.path\": \"" + SSH.replace("\\", "\\\\") + "\","),
                Files.readString(settings));
    }

    @Test
    void aLinkCannotRedirectTheEditIntoTheUsualProfile() throws Exception {
        var usual = Files.createDirectories(appData.resolve("usual/User"));
        Files.createSymbolicLink(appData.resolve("vscode"), usual.getParent());
        assertThrows(IOException.class, () -> SetupCommand.installBridge("Fedora", "dev", appData, WINDOWS));
        assertFalse(Files.exists(usual.resolve("settings.json")));

        var realSettings = usual.resolve("settings.json");
        Files.writeString(realSettings, "{}");
        var linkedSettings = appData.resolve("settings.json");
        Files.createSymbolicLink(linkedSettings, realSettings);
        assertThrows(IOException.class, () -> VscodeSettings.setSshPath(linkedSettings, SSH));
        assertEquals("{}", Files.readString(realSettings));
    }

    @Test
    void unreadableSettingsLeaveThePreviousChoiceAndFileIntact() throws Exception {
        var settings = Files.createDirectories(appData.resolve("vscode/User")).resolve("settings.json");
        SetupCommand.configure(ScriptedPrompts.lines("2"), "Fedora");
        for (String invalid : List.of("{?}", "{,}", "[]", "{\"a\": 1, \"a\": 2}")) {
            Files.writeString(settings, invalid);
            var failure = assertThrows(IOException.class, () -> SetupCommand.configure(ScriptedPrompts.lines("1"),
                    "Fedora", distro -> SetupCommand.installBridge(distro, "dev", appData, WINDOWS)));
            assertTrue(failure.getMessage().contains(settings.toString()), failure::getMessage);
            assertEquals(invalid, Files.readString(settings));
            assertEquals("", VscodeProfile.selection().orElseThrow());
        }
    }
}
