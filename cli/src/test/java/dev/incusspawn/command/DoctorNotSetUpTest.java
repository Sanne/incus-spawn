package dev.incusspawn.command;

import dev.incusspawn.config.McpConfig;
import dev.incusspawn.config.SpawnConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Doctor names a step a person has not run as a note, never as a problem (#2407). */
@ExtendWith(IsolatedHome.class)
class DoctorNotSetUpTest {

    @Test
    void eachStepNotSetUpIsANote() {
        var findings = DoctorCommand.notSetUp(new SpawnConfig(), HostSetup.UserNamespaces.FREE);
        assertEquals(List.of("Template search paths", "Code directories", "Agent access over MCP"),
                findings.stream().map(DoctorCommand.Finding::label).toList());
        assertTrue(findings.stream().noneMatch(f -> f.status().isProblem()), findings.toString());
    }

    @Test
    void aStepSetUpIsNotNamed() throws Exception {
        var config = new SpawnConfig();
        config.setSearchPaths(List.of("/srv/templates"));
        config.setHostPaths(List.of("/srv/code"));
        Files.createDirectories(McpConfig.file().getParent());
        Files.writeString(McpConfig.file(), "templates: [tpl-agent]\n");
        assertEquals(List.of(), DoctorCommand.notSetUp(config, HostSetup.UserNamespaces.FREE));
    }

    /** On a host whose AppArmor restricts user namespaces, the Podman step is a note until someone answers it (#3010). */
    @Test
    void theRestrictionNobodyAgreedToLiftIsANote(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var findings = DoctorCommand.notSetUp(new SpawnConfig(), HostSetup.UserNamespaces.ASKS);
        assertEquals("Podman and Docker in instances", findings.getLast().label());
        assertTrue(findings.getLast().detail().contains("'isx init podman' asks"), findings.getLast().detail());
        assertFalse(findings.getLast().status().isProblem());

        var restriction = dir.resolve("restrict");
        var conf = dir.resolve("99-incus-spawn-userns.conf");
        var uidMap = dir.resolve("uid_map");
        var marker = dir.resolve("container");
        Files.writeString(uidMap, "         0          0 4294967295\n");
        assertEquals(HostSetup.UserNamespaces.FREE, HostSetup.userNamespaces(restriction, conf, uidMap, marker), "a kernel without AppArmor");
        Files.writeString(restriction, "0\n");
        assertEquals(HostSetup.UserNamespaces.FREE, HostSetup.userNamespaces(restriction, conf, uidMap, marker), "the restriction off");
        Files.writeString(restriction, "1\n");
        assertEquals(HostSetup.UserNamespaces.ASKS, HostSetup.userNamespaces(restriction, conf, uidMap, marker));
        Files.writeString(conf, HostSetup.USERNS_CONTENT);
        assertEquals(HostSetup.UserNamespaces.FREE, HostSetup.userNamespaces(restriction, conf, uidMap, marker), "a yes given before");
    }

    /**
     * Inside a container the switch is the outermost host's, which no sudo there can write: isx
     * never asks, and doctor says who can lift it, even after a yes that could not take (#3010).
     */
    @Test
    void inAContainerOnlyTheOutermostHostLiftsIt(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var restriction = dir.resolve("restrict");
        var conf = dir.resolve("99-incus-spawn-userns.conf");
        var uidMap = dir.resolve("uid_map");
        var marker = dir.resolve("container");
        Files.writeString(restriction, "1\n");
        // An unprivileged container's map, as in an isx instance
        Files.writeString(uidMap, "         0    1000000       1000\n      1000       1000          1\n");
        assertEquals(HostSetup.UserNamespaces.OUTER_HOST, HostSetup.userNamespaces(restriction, conf, uidMap, marker));
        Files.writeString(conf, HostSetup.USERNS_CONTENT);
        assertEquals(HostSetup.UserNamespaces.OUTER_HOST, HostSetup.userNamespaces(restriction, conf, uidMap, marker), "a yes given in the container");
        // A privileged container maps the whole range, and systemd's marker says it is one
        Files.writeString(uidMap, "         0          0 4294967295\n");
        Files.writeString(marker, "lxc\n");
        assertEquals(HostSetup.UserNamespaces.OUTER_HOST, HostSetup.userNamespaces(restriction, conf, uidMap, marker));
        // A rootful Podman or Docker container maps the whole range too, and runs no systemd: its own file says it
        var containerenv = dir.resolve(".containerenv");
        Files.writeString(containerenv, "");
        assertEquals(HostSetup.UserNamespaces.OUTER_HOST,
                HostSetup.userNamespaces(restriction, conf, uidMap, dir.resolve("absent"), containerenv));

        var findings = DoctorCommand.notSetUp(new SpawnConfig(), HostSetup.UserNamespaces.OUTER_HOST);
        assertEquals("Podman and Docker in instances", findings.getLast().label());
        var detail = findings.getLast().detail();
        assertTrue(detail.contains("only the outermost host can lift"), detail);
        assertFalse(detail.contains("asks"), detail);
    }
}
