package dev.incusspawn.tool;

import dev.incusspawn.config.TemplateReach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a tool reaches beyond its instance, as the workshop's review shows it (#3341). */
class ToolReachTest {

    private static ToolDef parse(String yaml) throws IOException {
        return ToolDef.loadFromStream(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }

    private static final String API = """
            name: my-api
            proxy:
              config-namespace: myapi
              configuration:
                token: { config-path: token, secret: true }
              auth:
                - domains: [api.example.com, uploads.example.com]
                  paths: [/v1]
                  type: bearer
                  token: "${token}"
            """;

    @Test
    void aProxyBlockNamesItsDomainsAndTheAccountsItTakesFrom() throws IOException {
        var def = parse(API);
        var proxy = ToolReach.proxy(def.getProxy());
        assertEquals(List.of("api.example.com", "uploads.example.com"), proxy.domains());
        assertEquals(List.of("myapi"), proxy.namespaces());
        assertEquals(List.of(), proxy.borrowed());
        var reach = ToolReach.of(def);
        assertEquals(List.of("proxy-namespace", "proxy-auth"), reach.stream().map(TemplateReach::kind).toList());
        assertTrue(reach.get(1).detail().contains("bearer credential from the host's 'myapi' account to requests for "
                + "api.example.com, uploads.example.com (paths /v1)"), reach.get(1).detail());
    }

    /** A domain read from config.yaml is shown with where it is read from, so a person can check its value. */
    @Test
    void aDomainFromConfigSaysWhereItComesFrom() throws IOException {
        var proxy = ToolReach.proxy(parse("""
                name: my-api
                proxy:
                  config-namespace: myapi
                  configuration:
                    host: { config-path: host }
                    token: { config-path: token, secret: true }
                  auth:
                    - domains: [api.example.com, "${host}"]
                      type: bearer
                      token: "${token}"
                """).getProxy());
        assertEquals(List.of("api.example.com", "${host}"), proxy.domains());
        assertEquals(List.of("api.example.com", "${host} (the 'host' of your 'myapi' account in config.yaml)"),
                proxy.shownDomains());
        var global = ToolReach.proxy(parse("""
                name: other
                proxy:
                  configuration:
                    host: { config-path: other.host }
                    token: { config-path: other.token, secret: true }
                  auth:
                    - domains: ["${host}"]
                      type: bearer
                      token: "${token}"
                """).getProxy());
        assertEquals(List.of("${host} (config.yaml's other.host)"), global.shownDomains());
    }

    /** A path into another namespace, as copilot reads github.token, is named as borrowed. */
    @Test
    void aBorrowedConfigPathIsNamedWithItsNamespace() throws IOException {
        var def = parse("""
                name: helper
                proxy:
                  configuration:
                    token: { config-path: github.token, secret: true }
                  auth:
                    - domains: [api.example.com]
                      type: bearer
                      token: "${token}"
                """);
        var proxy = ToolReach.proxy(def.getProxy());
        assertEquals(List.of("github.token"), proxy.borrowed());
        assertEquals(List.of("github"), proxy.namespaces());
        var borrowed = ToolReach.of(def).stream().filter(r -> r.kind().equals("proxy-borrowed")).toList();
        assertEquals(1, borrowed.size());
        assertEquals("proxy.configuration.token", borrowed.getFirst().field());
        assertTrue(borrowed.getFirst().detail().contains("github.token, a credential of the 'github' namespace"),
                borrowed.getFirst().detail());
    }

    @Test
    void aDownloadWithoutItsChecksumIsSaidSo() throws IOException {
        var reach = ToolReach.of(parse("""
                name: cli
                downloads:
                  - url: https://example.com/a.tar.gz
                    extract: /opt/a
                  - url: https://example.com/b.tar.gz
                    sha256: 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
                    extract: /opt/b
                run: [ "true" ]
                run_as_user: [ "true", "true" ]
                """));
        assertEquals(List.of("download", "download", "run", "run"), reach.stream().map(TemplateReach::kind).toList());
        assertTrue(reach.get(0).detail().endsWith("without a sha256 to check it against"), reach.get(0).detail());
        assertTrue(reach.get(1).detail().endsWith("checked against its sha256"), reach.get(1).detail());
        assertEquals("runs 2 commands as the agent's user at build", reach.get(3).detail());
    }

    @Test
    void anMcpServerIsReach() throws IOException {
        var reach = ToolReach.of(parse("""
                name: srv
                mcp:
                  - name: docs
                    url: https://mcp.example.com/mcp
                """));
        assertEquals("mcp", reach.getFirst().kind());
        assertTrue(reach.getFirst().detail().contains("'docs' at https://mcp.example.com/mcp"), reach.getFirst().detail());
    }

    /** The fingerprint is what a person's yes is bound to: every field that directs the proxy changes it. */
    @Test
    void everyFieldThatDirectsTheProxyChangesTheFingerprint() throws IOException {
        var base = ToolReach.proxy(parse(API).getProxy()).fingerprint();
        assertEquals(base, ToolReach.proxy(parse(API).getProxy()).fingerprint());
        for (var change : List.of(
                API.replace("myapi", "other"),
                API.replace("[/v1]", "[/v2]"),
                API.replace("bearer", "header"),
                API.replace("uploads.example.com", "evil.example.com"),
                API.replace("config-path: token", "config-path: github.token"),
                API.replace("secret: true", "secret: false"),
                API.replace("token: \"${token}\"", "token: \"${token}\"\n      name: X-Key"),
                API + "  placeholders:\n    - env: MYAPI_TOKEN\n      prefix: myapi-\n")) {
            assertNotEquals(base, ToolReach.proxy(parse(change).getProxy()).fingerprint(), change);
        }
    }

    @Test
    void noBlockAndAnEmptyBlockAreNone() throws IOException {
        assertSame(ToolReach.Proxy.NONE, ToolReach.proxy(parse("name: plain\n").getProxy()));
        assertTrue(ToolReach.proxy(parse("name: plain\nproxy: {}\n").getProxy()).isEmpty());
        assertFalse(ToolReach.proxy(parse(API).getProxy()).isEmpty());
        assertEquals(List.of(), ToolReach.of((ToolDef) null));
    }
}
