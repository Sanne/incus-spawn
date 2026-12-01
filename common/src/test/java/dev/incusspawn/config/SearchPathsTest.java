package dev.incusspawn.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A search path isx reads nothing from is said, not skipped in silence (#2848). */
class SearchPathsTest {

    @TempDir
    Path dir;

    @Test
    void aPathWithImagesOrToolsHasNoProblem() throws Exception {
        Files.createDirectories(dir.resolve("a/images"));
        Files.createDirectories(dir.resolve("b/tools"));
        assertEquals(List.of(), SearchPaths.problems(List.of(dir.resolve("a").toString(), dir.resolve("b").toString())));
    }

    @Test
    void aMissingPathIsNamed() {
        var missing = dir.resolve("nope").toString();
        var problems = SearchPaths.problems(List.of(missing));
        assertEquals(1, problems.size());
        assertTrue(problems.get(0).startsWith("Search path " + missing + " in config.yaml does not exist"), problems.get(0));
    }

    @Test
    void templatesAtTheTopLevelAreTheLikeliestMistake() throws Exception {
        Files.writeString(dir.resolve("mine.yaml"), "name: mine\n");
        var problem = SearchPaths.problem("~/tpls", dir);
        assertTrue(problem.startsWith("Search path ~/tpls in config.yaml has neither an images/ directory"), problem);
        assertTrue(problem.endsWith("Move the .yaml files at its top level into images/ or tools/."), problem);
    }

    @Test
    void anEmptyDirectoryIsNamedWithoutTheMoveAdvice() throws Exception {
        var problem = SearchPaths.problem("~/tpls", dir);
        assertTrue(problem.endsWith("so isx does not read anything from it"), problem);
        assertNull(SearchPaths.problem("~/tpls", Files.createDirectories(dir.resolve("x/images")).getParent()));
    }

    @Test
    void loadingTemplatesWarnsOfIt() {
        var warnings = new java.util.ArrayList<String>();
        ImageDef.loadAllWithConflicts(List.of(dir.toString()), warnings::add);
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith("Search path " + dir + " in config.yaml has neither")), warnings.toString());
    }
}
