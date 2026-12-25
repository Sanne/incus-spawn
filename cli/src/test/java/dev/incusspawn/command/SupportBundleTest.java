package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.util.RollingLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SupportBundleTest {

    private static final String TOKEN = "ghp_aBcDeFgHiJkLmNoPqRsTuVwXyZ0123456789";
    private static final Map<String, String> SECRETS = Map.of(TOKEN, "github.token");

    @Test
    @ExtendWith(IsolatedHome.class)
    void theMcpPolicyIsBundledAsParsedOrWithWhyItCannotBeUsed() throws Exception {
        assertTrue(SupportBundle.collectMcpPolicy().startsWith("# no mcp.yaml"));
        var file = McpConfig.file();
        Files.createDirectories(file.getParent());
        Files.writeString(file, "templates: [tpl-dev]  # approved by hand\nmax-instances: 3\n");
        var policy = SupportBundle.collectMcpPolicy();
        assertTrue(policy.contains("tpl-dev") && policy.contains("max-instances: 3"), policy);
        assertFalse(policy.contains("approved by hand"), "written from the parsed policy, not copied: " + policy);
        Files.writeString(file, "templates: [tpl-dev\n");
        assertTrue(SupportBundle.collectMcpPolicy().startsWith("# " + file), SupportBundle.collectMcpPolicy());
    }

    /** The upgrade state: isx mcp refuses everything, and the bundle must say so, not "approves none". */
    @Test
    @ExtendWith(IsolatedHome.class)
    void theMcpPolicyInTheBundleReportsALegacySectionWithNoMcpYaml() throws Exception {
        IsolatedHome.seed("mcp:\n  templates: [tpl-dev]\n");
        var policy = SupportBundle.collectMcpPolicy();
        assertTrue(policy.startsWith("# " + McpConfig.file() + " does not exist, and the mcp: section"),
                policy);
        assertTrue(policy.contains("refuses everything"), policy);

        Files.writeString(McpConfig.file(), "templates: [tpl-java]\n");
        policy = SupportBundle.collectMcpPolicy();
        assertTrue(policy.startsWith("# the mcp: section of config.yaml is no longer read"), policy);
        assertTrue(policy.contains("tpl-java"), policy);
    }

    /** Right after a rollover the bundle makes up a short log from the file before it, and only then. */
    @Test
    @ExtendWith(IsolatedHome.class)
    void aShortLogIsMadeUpFromTheOneBeforeIt() throws Exception {
        for (var log : List.of(Environment.clientLogFile(), Environment.proxyLogFile())) {
            var name = log.getFileName().toString();
            Files.createDirectories(log.getParent());
            Files.writeString(RollingLog.older(log, 1), lines("old", SupportBundle.LOG_TAIL_LINES));
            Files.writeString(log, lines("new", 3));
            var bundle = new SupportBundle(Map.of());
            bundle.addRollingLog(log);
            var previous = bundle.files().get(name + ".1");
            assertEquals(SupportBundle.LOG_TAIL_LINES - 3, previous.lines().count(), "only the lines " + name + " lacks");
            assertTrue(previous.endsWith("old " + SupportBundle.LOG_TAIL_LINES + "\n"), "the end of the older file");
            assertEquals(List.of(name + ".1", name), List.copyOf(bundle.files().keySet()), "older lines first");

            Files.writeString(log, lines("new", SupportBundle.LOG_TAIL_LINES));
            bundle = new SupportBundle(Map.of());
            bundle.addRollingLog(log);
            assertFalse(bundle.files().containsKey(name + ".1"), "a full tail needs no older file");
        }
    }

    @Test
    @ExtendWith(IsolatedHome.class)
    void aLogCutInsideAPasswordIsBundledWithoutTheLine() throws Exception {
        var log = Environment.clientLogFile();
        Files.createDirectories(log.getParent());
        // The bytes kept start inside the password
        var kept = "ter2secret@git.example/x ";
        var end = "\nlast line\n";
        Files.writeString(log, "https://bob:hun" + kept
                + "x".repeat(SupportBundle.LOG_TAIL_BYTES - kept.length() - end.length()) + end);
        var bundle = new SupportBundle(Map.of());
        bundle.addRollingLog(log);
        assertEquals("last line\n", bundle.files().get("client.log"));

        // The cut line goes only after the scrub, which knows a private key by the header in it
        var armour = "-".repeat(5); // built here, so that no secret scanner takes a fixture for a key
        end = " key: " + armour + "BEGIN PRIVATE KEY" + armour + "\n" + "k".repeat(64) + "\n" + armour + "END PRIVATE KEY" + armour + "\nlast line\n";
        Files.writeString(log, "https://bob:hun" + kept
                + "x".repeat(SupportBundle.LOG_TAIL_BYTES - kept.length() - end.length()) + end);
        bundle = new SupportBundle(Map.of());
        bundle.addRollingLog(log);
        assertEquals("last line\n", bundle.files().get("client.log"));
    }

    /** The log's last lines start inside a private key: its header is the one line more isx reads. */
    @Test
    @ExtendWith(IsolatedHome.class)
    void aLogWhoseLastLinesStartInsideAKeyIsBundledWithoutIt() throws Exception {
        var log = Environment.clientLogFile();
        Files.createDirectories(log.getParent());
        var armour = "-".repeat(5); // built here, so that no secret scanner takes a fixture for a key
        for (var header : List.of("key: " + armour + "BEGIN PRIVATE KEY" + armour, "k".repeat(64))) {
            var body = "k".repeat(64) + "\n" + "k".repeat(64) + "\n" + armour + "END PRIVATE KEY" + armour + "\n";
            Files.writeString(log, "older\n" + header + "\n" + body + lines("new", SupportBundle.LOG_TAIL_LINES - 3));
            var bundle = new SupportBundle(Map.of());
            bundle.addRollingLog(log);
            var shown = bundle.files().get("client.log");
            assertFalse(shown.contains("kkk") || shown.contains("END"), shown.substring(0, 200));
            assertTrue(shown.endsWith("new " + (SupportBundle.LOG_TAIL_LINES - 3) + "\n") && shown.contains("new 1\n"), shown.substring(0, 200));
        }
    }

    private static String lines(String word, int count) {
        var text = new StringBuilder();
        for (int i = 1; i <= count; i++) text.append(word).append(' ').append(i).append('\n');
        return text.toString();
    }

    @Test
    void everyFileIsScrubbedOnTheWayIn() throws Exception {
        var bundle = new SupportBundle(SECRETS);
        bundle.add("proxy.log", "injecting " + TOKEN + " for github.com\n");

        var written = bundle.files().get("proxy.log");
        assertFalse(written.contains(TOKEN), "the funnel exists so this cannot happen");
        assertTrue(written.contains("<isx:redacted:github.token>"));
        assertTrue(written.contains("for github.com"), "context around the secret survives");
    }

    @Test
    void scrubbingIsTalliedAcrossFiles() throws Exception {
        var bundle = new SupportBundle(SECRETS);
        bundle.add("proxy.log", TOKEN + "\n" + TOKEN + "\n");
        bundle.add("client.log", "auth with " + TOKEN + "\n");

        assertEquals(3, bundle.scrubHits().get("github.token"));
    }

    @Test
    void cleanContentIsWrittenThrough() throws Exception {
        var bundle = new SupportBundle(SECRETS);
        var content = "Status: RUNNING\nCA fingerprint: ab:cd\n";
        bundle.add("proxy-status.txt", content);

        assertEquals(content, bundle.files().get("proxy-status.txt"));
        assertTrue(bundle.scrubHits().isEmpty());
    }

    @Test
    void manifestListsRedactedKeysAndScrubCounts() throws Exception {
        var bundle = new SupportBundle(SECRETS);
        bundle.add("proxy.log", "leaked " + TOKEN + "\n");

        var manifest = bundle.redactionManifest(List.of("claude.oauthToken", "github.token"));
        assertTrue(manifest.contains("claude.oauthToken"), manifest);
        assertTrue(manifest.contains("github.token: 1"), manifest);
        assertTrue(manifest.contains("Config keys redacted (2)"), manifest);
    }

    @Test
    void manifestSaysWhenNothingWasConfigured() {
        var manifest = new SupportBundle(Map.of()).redactionManifest(List.of());
        assertTrue(manifest.contains("(none were configured)"), manifest);
        assertTrue(manifest.contains("(none)"), manifest);
        // The distinction the marker exists for — a reader of the bundle has to be told.
        assertTrue(manifest.contains("genuinely unset"), manifest);
    }
}
