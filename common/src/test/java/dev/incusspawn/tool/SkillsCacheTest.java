package dev.incusspawn.tool;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class SkillsCacheTest {
    @TempDir Path temp;
    @TempDir Path staging;
    private static final String ORM = "skills/contributors/hibernate-orm/";
    private static final String STYLE = "hibernate_orm_codestyle.xml";

    @BeforeEach
    void resolveSourceDirectory() throws IOException {
        temp = temp.toRealPath();
    }

    @Test
    void rejectsALocalSourceReplacedAfterResolution() throws Exception {
        var source = Files.createDirectory(temp.resolve("selected")).toRealPath();
        Files.delete(source);
        var other = Files.createDirectory(temp.resolve("other"));
        Files.writeString(other.resolve("SKILL.md"), "other");
        Files.createSymbolicLink(source, other);
        assertThrows(IOException.class, () -> LocalSkills.stage(source, "selected", staging));
        assertFalse(Files.exists(staging.resolve("selected/SKILL.md")));
    }

    @Test
    void selectsByNameAndDownloadsOnlyTheSelectedDirectory() throws Exception {
        try (var github = new FakeGitHub("o/r").file("legacy/SKILL.md", "legacy")
                .file("skills/flat/SKILL.md", "flat").file("skills/users/query/SKILL.md", "query")
                .file(ORM + "SKILL.md", "ORM").file(ORM + STYLE, "<style/>")
                .file("skills/flat/templates/SKILL.md", "template")
                .file(ORM + "scripts/check", "100755", "check")) {
            var cache = new SkillsCache(temp, github.apiBase(), github.rawBase());
            var http = HttpClient.newHttpClient();
            var skill = cache.fetch("o/r", "hibernate-orm", http).get("hibernate-orm");
            assertEquals("<style/>", Files.readString(skill.resolve(STYLE)));
            assertTrue(Files.isExecutable(skill.resolve("scripts/check")));
            assertTrue(github.requests().stream().filter(p -> p.startsWith("/raw/")).allMatch(p -> p.contains(ORM)));
            assertEquals(Set.of("legacy", "flat", "query", "hibernate-orm"), cache.fetch("o/r", null, http).keySet());
            var rawRequests = github.requests().stream().filter(p -> p.startsWith("/raw/")).count();
            cache.fetch("o/r", null, http);
            assertEquals(rawRequests, github.requests().stream().filter(p -> p.startsWith("/raw/")).count());
        }
    }

    @Test
    void localCatalogAndDirectDirectoryKeepSupportingFiles() throws Exception {
        for (var dir : new String[]{"legacy", "skills/flat", "skills/flat/templates", "skills/users/query", ORM}) {
            Files.writeString(Files.createDirectories(temp.resolve(dir)).resolve("SKILL.md"), dir);
        }
        var bytes = new byte[]{0, -1, 9};
        Files.write(temp.resolve(ORM).resolve(STYLE), bytes);
        var skills = LocalSkills.stage(temp, "catalog", Files.createTempDirectory(staging, "stage"));
        assertEquals(Set.of("legacy", "flat", "query", "hibernate-orm"), skills.keySet());
        assertArrayEquals(bytes, Files.readAllBytes(skills.get("hibernate-orm").resolve(STYLE)));
        assertEquals(Set.of("hibernate-orm"), LocalSkills.stage(temp.resolve(ORM), "hibernate-orm", Files.createTempDirectory(staging, "stage")).keySet());
        Files.createSymbolicLink(temp.resolve(ORM + "outside"), temp);
        assertThrows(IOException.class, () -> LocalSkills.stage(temp, "catalog", Files.createTempDirectory(staging, "stage")));
    }

    @Test
    void directoryLinkInCatalogNamesTheOffendingLink() throws Exception {
        var link = temp.resolve("review");
        Files.createSymbolicLink(link, Files.createDirectory(staging.resolve("v3")));
        Files.writeString(link.resolve("SKILL.md"), "review");
        var failure = assertThrows(IOException.class, () -> LocalSkills.stage(temp, "catalog", staging));
        assertTrue(failure.getMessage().contains(link.toString()));
    }

    @Test
    void unrelatedRootLinkIsIgnoredButLinkedCategoryIsReported() throws Exception {
        var target = Files.createDirectory(staging.resolve("shared-docs"));
        Files.createSymbolicLink(temp.resolve("docs"), target);
        var skills = Files.createDirectory(temp.resolve("skills"));
        Files.writeString(Files.createDirectory(skills.resolve("demo")).resolve("SKILL.md"), "demo");
        assertEquals(Set.of("demo"), LocalSkills.stage(temp, "catalog", staging).keySet());
        var link = Files.createSymbolicLink(skills.resolve("category"), target);
        var failure = assertThrows(IOException.class, () -> LocalSkills.stage(temp, "catalog", staging));
        assertTrue(failure.getMessage().contains(link.toString()));
    }

    @Test
    void failedTreeRefreshKeepsThePreviousSnapshot() throws Exception {
        try (var github = new FakeGitHub("o/r").file(ORM + "SKILL.md", "old").file(ORM + STYLE, "<style/>")) {
            var cache = new SkillsCache(temp, github.apiBase(), github.rawBase());
            var http = HttpClient.newHttpClient();
            cache.fetch("o/r", "hibernate-orm", http);
            github.moveHeadWithUnavailableTree("1".repeat(40), 429);
            var installed = cache.fetch("o/r", "hibernate-orm", http).get("hibernate-orm");
            assertEquals("old", Files.readString(installed.resolve("SKILL.md")));
            assertEquals("<style/>", Files.readString(installed.resolve(STYLE)));
            var cold = new SkillsCache(staging, github.apiBase(), github.rawBase());
            var error = assertThrows(IOException.class, () -> cold.fetch("o/r", "hibernate-orm", http));
            assertTrue(error.getMessage().contains("429") && error.getMessage().contains("rate limit"));
        }
    }

    @Test
    void aTreeThatIsNotUtf8IsRefusedNotReadWithReplacementCharacters() throws Exception {
        try (var github = new FakeGitHub("o/r").file(ORM + "SKILL.md", "ORM")
                .file("notes/" + FakeGitHub.INVALID_UTF8 + ".md", "elsewhere")) {
            var cache = new SkillsCache(temp, github.apiBase(), github.rawBase());
            assertThrows(java.nio.charset.CharacterCodingException.class,
                    () -> cache.fetch("o/r", "hibernate-orm", HttpClient.newHttpClient()));
        }
    }

    @Test
    void aRefThatIsNotUtf8KeepsThePreviousSnapshot() throws Exception {
        try (var github = new FakeGitHub("o/r").file(ORM + "SKILL.md", "old")) {
            var cache = new SkillsCache(temp, github.apiBase(), github.rawBase());
            var http = HttpClient.newHttpClient();
            cache.fetch("o/r", "hibernate-orm", http);
            github.moveHeadWithUnavailableTree(FakeGitHub.INVALID_UTF8, 200);
            var installed = cache.fetch("o/r", "hibernate-orm", http).get("hibernate-orm");
            assertEquals("old", Files.readString(installed.resolve("SKILL.md")));
        }
    }

    @Test
    void warmedDirectoryWorksOfflineWithItsAssets() throws Exception {
        SkillsCache cache;
        var http = HttpClient.newHttpClient();
        try (var github = new FakeGitHub("o/r").file(ORM + "SKILL.md", "ORM").file(ORM + STYLE, "<style/>")) {
            cache = new SkillsCache(temp, github.apiBase(), github.rawBase());
            cache.fetch("o/r", "hibernate-orm", http);
        }
        var skill = cache.fetch("o/r", "hibernate-orm", http).get("hibernate-orm");
        assertEquals("<style/>", Files.readString(skill.resolve(STYLE)));
    }

    @Test
    void unsafeMemberFailsBeforeAnyFileDownload() throws Exception {
        try (var github = new FakeGitHub("o/r").file(ORM + "SKILL.md", "ORM").file(ORM + "../outside", "outside")) {
            var cache = new SkillsCache(temp, github.apiBase(), github.rawBase());
            assertThrows(IOException.class, () -> cache.fetch("o/r", "hibernate-orm", HttpClient.newHttpClient()));
            assertFalse(github.requests().stream().anyMatch(p -> p.startsWith("/raw/")));
        }
    }

    @Test
    void duplicateDiagnosticsNameBothPathsBeforeDownloading() throws Exception {
        var first = "skills/contributors/demo";
        var second = "skills/users/demo";
        try (var github = new FakeGitHub("o/r").file(first + "/SKILL.md", "a").file(second + "/SKILL.md", "b")) {
            var cache = new SkillsCache(temp, github.apiBase(), github.rawBase());
            var failure = assertThrows(IOException.class, () -> cache.fetch("o/r", "demo", HttpClient.newHttpClient()));
            assertTrue(failure.getMessage().contains(first) && failure.getMessage().contains(second));
            assertFalse(github.requests().stream().anyMatch(p -> p.startsWith("/raw/")));
        }
        for (var dir : new String[]{first, second}) Files.createFile(Files.createDirectories(temp.resolve(dir)).resolve("SKILL.md"));
        var failure = assertThrows(IOException.class, () -> LocalSkills.stage(temp, "catalog", Files.createTempDirectory(staging, "stage")));
        assertTrue(failure.getMessage().contains(first) && failure.getMessage().contains(second));
    }
}
