package dev.incusspawn.graal;

import dev.incusspawn.config.SpawnConfig;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BakedHostStateFeatureTest {

    @Test
    void detectsCanariesInStringsPathsFilesUrisAndUrls() throws Exception {
        var guard = new BakedHostStateFeature("/isx-home-canary-abc", "isx-user-canary-abc", Map.of(), Map.of());

        guard.check("/isx-home-canary-abc/.cache/incus-spawn");
        guard.check(Path.of("/isx-home-canary-abc/.config/incus-spawn"));
        guard.check(new File("/isx-home-canary-abc/file"));
        guard.check(URI.create("file:///isx-home-canary-abc/archive.tar.xz"));
        guard.check(URI.create("file:///isx-home-canary-abc/other.tar.xz").toURL());
        guard.check("hello isx-user-canary-abc");

        var leaks = guard.leaks();
        assertEquals(6, leaks.size(), leaks.toString());
    }

    @Test
    void detectsEmbeddedBuilderPathsWithoutFlaggingGuestHomeEqualsRoot() {
        var guard = new BakedHostStateFeature("/canary-home", "canary-user",
                Map.of("/root", "$HOME", "/work/target/build", "user.dir"),
                Map.of("ghp_supersecretvalue", "GITHUB_TOKEN"));

        // Guest literal in ToolVerifier ("HOME=/root") must NOT false-positive when builder runs as root
        guard.check("HOME=/root");
        guard.check("/home/agentuser/.config");
        assertTrue(guard.leaks().isEmpty(), () -> "unexpected leaks: " + guard.leaks());

        // Bare builder home, prefix, embedded URI, and env secret MUST be caught
        guard.check("/root");
        guard.check("file:///root/.cache/incus-spawn/downloads");
        guard.check("--work=/work/target/build/tmp");
        guard.check("Authorization: Bearer ghp_supersecretvalue");

        var leaks = guard.leaks();
        assertEquals(4, leaks.size(), leaks.toString());
        assertTrue(leaks.stream().noneMatch(l -> l.contains("ghp_supersecretvalue")),
                "secret value must be withheld from the report: " + leaks);
    }

    @Test
    void detectsLiveForbiddenRuntimeOnlyInstancesInImageHeap() {
        var guard = new BakedHostStateFeature("/canary-home", "canary-user", Map.of(), Map.of());

        guard.check(new SpawnConfig());

        assertEquals(1, guard.leaks().size(), guard.leaks().toString());
        assertTrue(guard.leaks().iterator().next().contains(SpawnConfig.class.getName()));
    }

    @Test
    void everyCommonForbiddenHeapTypeIsAConcreteClass() throws Exception {
        for (var className : BakedHostStateFeature.COMMON_FORBIDDEN_HEAP_TYPES) {
            var type = Class.forName(className, false, getClass().getClassLoader());
            // The guard compares an object's own class name, which is never an abstract class's
            assertFalse(Modifier.isAbstract(type.getModifiers()), className + " is abstract: list its subclasses");
        }
    }
}
