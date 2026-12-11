package dev.incusspawn.proxy;

import dev.incusspawn.config.MavenRepositories;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CachedRepositoryRulesTest {

    private static MavenRepositories.Entry wellKnown(String domain) {
        return MavenRepositories.WELL_KNOWN.stream().filter(e -> e.domain().equals(domain)).findFirst().orElseThrow();
    }

    @Test
    void aWellKnownRepositoryIsCachedWhileNoToolInjectsAtItsHost() {
        assertFalse(CachedRepositoryRules.yields(wellKnown("dl.google.com"), List.of()));
        assertNull(CachedRepositoryRules.repositoryRefusal(wellKnown("dl.google.com"), List.of()));
    }

    @Test
    void aWellKnownRepositoryStepsAsideSilentlyForAToolThatInjectsAtItsHost() {
        var injecting = new ResolvedToolProxy("company", "dl.google.com", null, Map.of(), Set.of("company"));
        assertTrue(CachedRepositoryRules.yields(wellKnown("dl.google.com"), List.of(injecting)));
        var warnings = new ArrayList<String>();
        CachedRepositoryRules.check(MavenRepositories.WELL_KNOWN, List.of(), List.of(injecting), warnings::add);
        assertEquals(List.of(), warnings, "config.yaml never named it, so nothing is warned");
    }

    @Test
    void aDeclaredRepositoryNeverYields() {
        var injecting = new ResolvedToolProxy("company", "maven.example.com", null, Map.of(), Set.of("company"));
        var declared = new MavenRepositories.Entry("maven.example.com", "/", MavenRepositories.Confirm.SIDECAR, false,
                java.time.Duration.ZERO, java.time.Duration.ZERO, null);
        assertFalse(CachedRepositoryRules.yields(declared, List.of(injecting)));
        assertNotNull(CachedRepositoryRules.repositoryRefusal(declared, List.of(injecting)));
    }
}
