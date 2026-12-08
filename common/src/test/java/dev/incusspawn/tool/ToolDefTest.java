package dev.incusspawn.tool;

import dev.incusspawn.proxy.ProofCarriers;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class ToolDefTest {

    @Test
    void parseCompleteTool() throws Exception {
        var yaml = """
                name: test-tool
                description: A test tool
                packages:
                  - pkg-one
                  - pkg-two
                run:
                  - echo hello
                  - echo world
                run_as_user:
                  - whoami
                files:
                  - path: /etc/test.conf
                    content: |
                      key=value
                    owner: testuser:testuser
                env:
                  - name: FOO
                    value: bar
                verify: test-tool --version
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals("test-tool", def.getName());
        assertEquals("A test tool", def.getDescription());
        assertEquals(2, def.getPackages().size());
        assertEquals("pkg-one", def.getPackages().get(0));
        assertEquals("pkg-two", def.getPackages().get(1));
        assertEquals(2, def.getRun().size());
        assertEquals("echo hello", def.getRun().get(0));
        assertEquals(1, def.getRunAsUser().size());
        assertEquals("whoami", def.getRunAsUser().get(0));
        assertEquals(1, def.getFiles().size());
        assertEquals("/etc/test.conf", def.getFiles().get(0).getPath());
        assertEquals("key=value\n", def.getFiles().get(0).getContent());
        assertEquals("testuser:testuser", def.getFiles().get(0).getOwner());
        assertEquals(1, def.getEnv().size());
        assertEquals("FOO", def.getEnv().get(0).getName());
        assertEquals("bar", def.getEnv().get(0).getValue());
        assertEquals("test-tool --version", def.getVerify());
    }

    @Test
    void parseToolWithDownloads() throws Exception {
        var yaml = """
                name: maven-3
                downloads:
                  - url: https://example.com/maven-3.9.14-bin.tar.gz
                    sha256: abc123def456
                    extract: /opt
                    links:
                      /opt/maven-3.9.14/bin/mvn: /usr/local/bin/mvn
                      /opt/maven-3.9.14/bin/mvnDebug: /usr/local/bin/mvnDebug
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals(1, def.getDownloads().size());
        var dl = def.getDownloads().get(0);
        assertEquals("https://example.com/maven-3.9.14-bin.tar.gz", dl.getUrl());
        assertEquals("abc123def456", dl.getSha256());
        assertEquals("/opt", dl.getExtract());
        assertEquals(2, dl.getLinks().size());
        assertEquals("/usr/local/bin/mvn", dl.getLinks().get("/opt/maven-3.9.14/bin/mvn"));
        assertEquals("/usr/local/bin/mvnDebug", dl.getLinks().get("/opt/maven-3.9.14/bin/mvnDebug"));
    }

    @Test
    void parseToolWithDownloadsNoSha256() throws Exception {
        var yaml = """
                name: tool-no-sha
                downloads:
                  - url: https://example.com/tool.tar.gz
                    extract: /opt
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals(1, def.getDownloads().size());
        var dl = def.getDownloads().get(0);
        assertEquals("https://example.com/tool.tar.gz", dl.getUrl());
        assertNull(dl.getSha256());
        assertEquals("/opt", dl.getExtract());
        assertTrue(dl.getLinks().isEmpty());
        assertFalse(dl.isExtractInContainer());
    }

    @Test
    void parseDownloadWithDestinationFileAndNoExtract() throws Exception {
        var yaml = """
                name: maven-completion
                downloads:
                  - url: https://example.com/bash_completion.bash
                    destination_file: ~/.bashrc.d/maven-bash-completion.sh
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        var dl = def.getDownloads().get(0);
        assertEquals("~/.bashrc.d/maven-bash-completion.sh", dl.getDestinationFile());
        assertNull(dl.getExtract());
    }

    @Test
    void parseToolWithExtractInContainer() throws Exception {
        var yaml = """
                name: idea-backend
                downloads:
                  - url: https://example.com/idea.tar.gz
                    sha256: abc123
                    extract: /opt
                    extract_in_container: true
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals(1, def.getDownloads().size());
        var dl = def.getDownloads().get(0);
        assertTrue(dl.isExtractInContainer());
    }

    @Test
    void parseMinimalTool() throws Exception {
        var yaml = "name: minimal\n";
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals("minimal", def.getName());
        assertEquals("", def.getDescription());
        assertTrue(def.getDownloads().isEmpty());
        assertTrue(def.getPackages().isEmpty());
        assertTrue(def.getRun().isEmpty());
        assertTrue(def.getRunAsUser().isEmpty());
        assertTrue(def.getFiles().isEmpty());
        assertTrue(def.getEnv().isEmpty());
        assertTrue(def.getRequires().isEmpty());
        assertNull(def.getVerify());
    }

    @Test
    void aLiteralAuthDomainIsLowercasedAndAReferenceKeepsItsCase() throws Exception {
        // The proxy matches a request's name lowercased: a capital here would never match it
        var def = ToolDef.loadFromStream(toStream("""
                name: capitals
                proxy:
                  configuration:
                    apiHost: {}
                  auth:
                    - domains: [API.Example.com, "*.CDN.Example.com", "${apiHost}"]
                """));
        assertEquals(List.of("api.example.com", "*.cdn.example.com", "${apiHost}"),
                def.getProxy().getAuth().getFirst().getDomains());
    }

    @Test
    void emptyListItemsAreDroppedFromEveryList() throws Exception {
        // A bare '-' (or '~') arrives as null; no reader of these lists expects one
        var def = ToolDef.loadFromStream(toStream("""
                name: blanks
                downloads: [~]
                packages: [git, ~]
                run: [~, echo hi]
                run_as_user: [~]
                files: [~]
                actions: [~]
                package_repos: [~]
                parameters:
                  flavour:
                    type: enum
                    options: [a, ~]
                proxy:
                  configuration:
                    key:
                      help: [~, see docs]
                  placeholders: [~]
                  auth:
                    - domains: [~, api.example.com]
                """));
        assertEquals(List.of(), def.getDownloads());
        assertEquals(List.of("git"), def.getPackages());
        assertEquals(List.of("echo hi"), def.getRun());
        assertEquals(List.of(), def.getRunAsUser());
        assertEquals(List.of(), def.getFiles());
        assertEquals(List.of(), def.getActions());
        assertEquals(List.of(), def.getPackageRepos());
        assertEquals(List.of("a"), def.getParameters().get("flavour").getOptions());
        assertEquals(List.of("see docs"), def.getProxy().getConfiguration().get("key").getHelp());
        assertEquals(List.of(), def.getProxy().getPlaceholders());
        assertEquals(List.of("api.example.com"), def.getProxy().getAuth().getFirst().getDomains());
    }

    @Test
    void parseActionMacosApp() throws Exception {
        var yaml = """
                name: gateway
                actions:
                  - id: gateway
                    label: Open in Gateway
                    type: url
                    url: "jetbrains-gateway://connect"
                    macos_app: com.jetbrains.gateway
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));
        assertEquals("com.jetbrains.gateway", def.getActions().getFirst().getMacosApp());
    }

    @Test
    void parseRequiresField() throws Exception {
        var yaml = """
                name: idea-backend
                requires:
                  - sshd
                  - other-tool
                run:
                  - echo hello
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));
        assertEquals(2, def.getRequires().size());
        assertEquals("sshd", def.getRequires().get(0).getName());
        assertEquals("other-tool", def.getRequires().get(1).getName());
    }

    @Test
    void parseToolWithReady() throws Exception {
        var yaml = """
                name: sshd
                packages:
                  - openssh-server
                ready: systemctl is-active sshd
                verify: sshd -t
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals("sshd", def.getName());
        assertEquals("systemctl is-active sshd", def.getReady());
        assertEquals("sshd -t", def.getVerify());
    }

    @Test
    void parseMinimalToolHasNullReady() throws Exception {
        var yaml = "name: minimal\n";
        var def = ToolDef.loadFromStream(toStream(yaml));
        assertNull(def.getReady());
    }

    @Test
    void fingerprintUnchangedByReady() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                packages:
                  - openssh-server
                verify: sshd -t
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                packages:
                  - openssh-server
                verify: sshd -t
                ready: systemctl is-active sshd
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void ignoresUnknownFields() throws Exception {
        var yaml = """
                name: flexible
                future_field: should be ignored
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));
        assertEquals("flexible", def.getName());
    }

    @Test
    void fileEntryWithoutOwner() throws Exception {
        var yaml = """
                name: files-test
                files:
                  - path: /tmp/test
                    content: hello
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));
        assertEquals(1, def.getFiles().size());
        assertEquals("/tmp/test", def.getFiles().get(0).getPath());
        assertEquals("hello", def.getFiles().get(0).getContent());
        assertNull(def.getFiles().get(0).getOwner());
    }

    // --- contentFingerprint tests ---

    @Test
    void fingerprintStableForSameInput() throws Exception {
        var yaml = """
                name: test
                packages:
                  - alpha
                  - beta
                env:
                  - name: FOO
                    value: "1"
                  - name: BAR
                    value: "2"
                """;
        var def1 = ToolDef.loadFromStream(toStream(yaml));
        var def2 = ToolDef.loadFromStream(toStream(yaml));
        assertEquals(def1.contentFingerprint(), def2.contentFingerprint());
    }

    @Test
    void fingerprintIgnoresPackageOrder() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                packages:
                  - alpha
                  - beta
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                packages:
                  - beta
                  - alpha
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintIgnoresEnvOrder() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                env:
                  - name: FOO
                    value: "1"
                  - name: BAR
                    value: "2"
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                env:
                  - name: BAR
                    value: "2"
                  - name: FOO
                    value: "1"
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintIgnoresNameAndDescription() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: tool-a
                description: First tool
                packages:
                  - pkg
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: tool-b
                description: Second tool
                packages:
                  - pkg
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenPackageAdded() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                packages:
                  - alpha
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                packages:
                  - alpha
                  - beta
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenRunCommandChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                run:
                  - echo hello
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                run:
                  - echo world
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenVerifyChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                verify: cmd --version
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                verify: cmd --help
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void agentNoteIsParsed() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: jtreg
                agent_note: |
                  configure has no env auto-detect for jtreg;
                  --with-jtreg=/opt/jtreg is the only way in.
                """));
        assertTrue(def.getAgentNote().contains("--with-jtreg=/opt/jtreg"));
    }

    @Test
    void skillsAreOptionalAndDefaultToEmpty() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: zmx
                description: session attach/detach
                """));
        assertTrue(def.getSkills().getList().isEmpty());
        assertNull(def.getSkills().getRepo());
    }

    @Test
    void skillsAcceptListShorthand() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: mvnd
                skills:
                  - owner/catalog@mvnd-builds
                """));
        assertEquals(List.of("owner/catalog@mvnd-builds"), def.getSkills().getList());
    }

    @Test
    void skillsAcceptRepoAndListForm() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: mvnd
                skills:
                  repo: owner/catalog
                  list:
                    - mvnd-builds
                """));
        assertEquals("owner/catalog", def.getSkills().getRepo());
        assertEquals(List.of("mvnd-builds"), def.getSkills().getList());
    }

    @Test
    void fingerprintChangesWhenToolSkillAdded() throws Exception {
        // A tool's skill is baked into every image installing it, so adding one
        // must mark those templates out of sync.
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                skills:
                  - owner/catalog@thing
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenAgentNoteChanges() throws Exception {
        // agent_note is baked into the generated /etc/claude-code/CLAUDE.md, so
        // editing one must rebuild; contrast fingerprintIgnoresDescriptionChanges.
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                agent_note: one thing
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                agent_note: another thing
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintIgnoresDescriptionChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                description: one thing
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                description: a completely different thing
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenDownloadUrlChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/v1.tar.gz
                    sha256: abc123
                    extract: /opt
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/v2.tar.gz
                    sha256: abc123
                    extract: /opt
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintStableForLinkMapOrder() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc
                    extract: /opt
                    links:
                      /opt/bin/a: /usr/local/bin/a
                      /opt/bin/b: /usr/local/bin/b
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc
                    extract: /opt
                    links:
                      /opt/bin/b: /usr/local/bin/b
                      /opt/bin/a: /usr/local/bin/a
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenRunAsUserChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                run_as_user:
                  - echo hello
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                run_as_user:
                  - echo world
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintSensitiveToRunOrder() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                run:
                  - step-one
                  - step-two
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                run:
                  - step-two
                  - step-one
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintSensitiveToRunAsUserOrder() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                run_as_user:
                  - step-one
                  - step-two
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                run_as_user:
                  - step-two
                  - step-one
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenFileChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                files:
                  - path: /etc/test.conf
                    content: old
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                files:
                  - path: /etc/test.conf
                    content: new
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenFilePathChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                files:
                  - path: /etc/a.conf
                    content: same
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                files:
                  - path: /etc/b.conf
                    content: same
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenFileOwnerChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                files:
                  - path: /etc/test.conf
                    content: data
                    owner: root:root
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                files:
                  - path: /etc/test.conf
                    content: data
                    owner: user:user
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenRequiresChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                requires:
                  - sshd
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                requires:
                  - sshd
                  - other-tool
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintIgnoresRequiresOrder() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                requires:
                  - alpha
                  - beta
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                requires:
                  - beta
                  - alpha
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenDownloadSha256Changes() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: def456
                    extract: /opt
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenDownloadExtractChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /usr/local
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenDownloadDestinationFileChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.zip
                    destination_file: /opt/tool.zip
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.zip
                    destination_file: /tmp/tool.zip
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenDownloadLinkAdded() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc
                    extract: /opt
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc
                    extract: /opt
                    links:
                      /opt/bin/tool: /usr/local/bin/tool
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenExtractInContainerChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                    extract_in_container: true
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void parseToolWithPackageRepos() throws Exception {
        var yaml = """
                name: mise
                package_repos:
                  - type: copr
                    name: jdxcode/mise
                packages:
                  - mise
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals("mise", def.getName());
        assertEquals(1, def.getPackageRepos().size());
        assertEquals("copr", def.getPackageRepos().get(0).getType());
        assertEquals("jdxcode/mise", def.getPackageRepos().get(0).getName());
        assertEquals(1, def.getPackages().size());
        assertEquals("mise", def.getPackages().get(0));
    }

    @Test
    void parseMinimalToolHasEmptyPackageRepos() throws Exception {
        var yaml = "name: minimal\n";
        var def = ToolDef.loadFromStream(toStream(yaml));
        assertTrue(def.getPackageRepos().isEmpty());
    }

    @Test
    void fingerprintChangesWhenPackageRepoAdded() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                packages:
                  - mise
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                package_repos:
                  - type: copr
                    name: jdxcode/mise
                packages:
                  - mise
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintIgnoresPackageRepoOrder() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                package_repos:
                  - type: copr
                    name: alpha/repo
                  - type: copr
                    name: beta/repo
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                package_repos:
                  - type: copr
                    name: beta/repo
                  - type: copr
                    name: alpha/repo
                """));
        assertEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    // --- compositeFingerprints tests ---

    @Test
    void compositeNoDepsMatchesRaw() {
        var raw = new TreeMap<>(Map.of("toolA", "fp-a", "toolB", "fp-b"));
        var deps = new TreeMap<String, List<String>>();
        var result = ToolDef.compositeFingerprints(raw, deps);
        assertEquals("fp-a", result.get("toolA"));
        assertEquals("fp-b", result.get("toolB"));
    }

    @Test
    void compositeIncludesTransitiveDep() {
        var raw = new TreeMap<>(Map.of("parent", "fp-parent", "child", "fp-child"));
        var deps = new TreeMap<>(Map.of("parent", List.of("child")));
        var result = ToolDef.compositeFingerprints(raw, deps);
        assertEquals("fp-child", result.get("child"), "Leaf tool should keep raw fp");
        assertNotEquals("fp-parent", result.get("parent"), "Tool with deps should get composite fp");
    }

    @Test
    void compositeChangesWhenDepChanges() {
        var deps = new TreeMap<>(Map.of("parent", List.of("child")));
        var r1 = ToolDef.compositeFingerprints(new TreeMap<>(Map.of("parent", "fp-p", "child", "v1")), deps);
        var r2 = ToolDef.compositeFingerprints(new TreeMap<>(Map.of("parent", "fp-p", "child", "v2")), deps);
        assertNotEquals(r1.get("parent"), r2.get("parent"), "Dep change should propagate to parent");
    }

    @Test
    void compositeHandlesCycle() {
        var raw = new TreeMap<>(Map.of("a", "fp-a", "b", "fp-b"));
        var deps = new TreeMap<>(Map.of("a", List.of("b"), "b", List.of("a")));
        assertDoesNotThrow(() -> ToolDef.compositeFingerprints(raw, deps));
    }

    /**
     * A tool in a {@code requires} cycle has one fingerprint whatever else is fingerprinted with
     * it: the build fingerprints one template's tools, the TUI and {@code isx build --out-of-sync}
     * every template's, and they compare the same stamp (#1142).
     */
    @Test
    void compositeOfACycleDoesNotDependOnTheOtherToolsFingerprinted() {
        var deps = new TreeMap<>(Map.of("a", List.of("b"), "b", List.of("a"), "0-uses-b", List.of("b")));
        var alone = ToolDef.compositeFingerprints(new TreeMap<>(Map.of("a", "fp-a", "b", "fp-b")), deps);
        var withOthers = ToolDef.compositeFingerprints(
                new TreeMap<>(Map.of("a", "fp-a", "b", "fp-b", "0-uses-b", "fp-0")), deps);
        assertEquals(alone.get("a"), withOthers.get("a"));
        assertEquals(alone.get("b"), withOthers.get("b"));
    }

    @Test
    void compositeStableForDepOrder() {
        var raw = new TreeMap<>(Map.of("parent", "fp-p", "depA", "fp-a", "depB", "fp-b"));
        var deps1 = new TreeMap<>(Map.of("parent", List.of("depA", "depB")));
        var deps2 = new TreeMap<>(Map.of("parent", List.of("depB", "depA")));
        var r1 = ToolDef.compositeFingerprints(raw, deps1);
        var r2 = ToolDef.compositeFingerprints(raw, deps2);
        assertEquals(r1.get("parent"), r2.get("parent"), "Dep order should not affect composite fp");
    }

    @Test
    void parseDownloadWithArch() throws Exception {
        var yaml = """
                name: starship
                downloads:
                  - url: https://example.com/starship-x86_64.tar.gz
                    sha256: abc123
                    extract: /tmp/starship
                    arch: x86_64
                  - url: https://example.com/starship-aarch64.tar.gz
                    sha256: def456
                    extract: /tmp/starship
                    arch: aarch64
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertEquals(2, def.getDownloads().size());
        assertEquals("x86_64", def.getDownloads().get(0).getArch());
        assertEquals("aarch64", def.getDownloads().get(1).getArch());
    }

    @Test
    void parseDownloadWithoutArchHasNullArch() throws Exception {
        var yaml = """
                name: maven-3
                downloads:
                  - url: https://example.com/maven.tar.gz
                    sha256: abc123
                    extract: /opt
                """;
        var def = ToolDef.loadFromStream(toStream(yaml));

        assertNull(def.getDownloads().get(0).getArch());
    }

    @Test
    void fingerprintChangesWhenArchChanges() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                    arch: x86_64
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                    arch: aarch64
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void fingerprintChangesWhenArchAddedToDownload() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                downloads:
                  - url: https://example.com/tool.tar.gz
                    sha256: abc123
                    extract: /opt
                    arch: x86_64
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void builtinHeadroomToolLoads() throws Exception {
        try (var is = getClass().getClassLoader().getResourceAsStream("tools/headroom.yaml")) {
            assertNotNull(is, "headroom.yaml must be on the classpath");
            var def = ToolDef.loadFromStream(is);

            assertEquals("headroom", def.getName());
            assertEquals(List.of("claude"),
                    def.getRequires().stream().map(ToolDef.ToolRef::getName).toList());
            // The bus logind needs to start headroom-proxy's user manager; the base image has none (#1520)
            // and Python 3.14: Fedora 45's python3 is 3.15, which headroom's fastuuid has no
            // wheel for and cannot be built for (PyO3 stops at 3.14), so pip on it failed the build
            assertEquals(List.of("python3.14", "systemd-pam", "dbus-broker"), def.getPackages());
            assertNotNull(def.getRun());
            assertFalse(def.getRun().isEmpty());
            var install = String.join("\n", def.getRunAsUser());
            assertTrue(install.contains("python3.14 -m venv"), install);
            assertFalse(install.contains("pip install --user"), install);
            assertNotNull(def.getVerify());
            assertNotNull(def.getReady());

            var envNames = def.getEnv().stream()
                    .map(e -> e.getName())
                    .toList();
            assertTrue(envNames.contains("ANTHROPIC_BASE_URL"),
                    "headroom must set ANTHROPIC_BASE_URL");
            assertFalse(envNames.contains("HEADROOM_TLS_STRICT"),
                    "headroom should not set HEADROOM_TLS_STRICT (root cause is fixed in cert generation)");
        }
    }

    @Test
    void builtinAtlassianMcpToolLoads() throws Exception {
        try (var is = getClass().getClassLoader().getResourceAsStream("tools/atlassian-mcp.yaml")) {
            assertNotNull(is, "atlassian-mcp.yaml must be on the classpath");
            var def = ToolDef.loadFromStream(is);

            assertEquals("atlassian-mcp", def.getName());
            // Every agent in the image gets the server, so none is required (#2206)
            assertEquals(List.of(), def.getRequires());
            assertNotNull(def.getProxy());
            assertEquals("atlassian", def.getProxy().getConfigNamespace());

            var configEntries = def.getProxy().getConfiguration();
            assertTrue(configEntries.containsKey("email"), "must declare email config entry");
            assertFalse(configEntries.get("email").isSecret(), "email is not secret");
            assertTrue(configEntries.containsKey("api-token"), "must declare api-token config entry");
            assertTrue(configEntries.get("api-token").isSecret(), "api-token is secret");

            var authEntries = def.getProxy().getAuth();
            assertEquals(1, authEntries.size());
            assertEquals(List.of("mcp.atlassian.com"), authEntries.get(0).getDomains());
            assertEquals("basic", authEntries.get(0).getType());

            assertEquals(List.of(), def.getRunAsUser());
            var server = new YamlToolSetup(def).mcpServers(Map.of()).getFirst();
            assertEquals("https://mcp.atlassian.com/v2/mcp", server.url());
            // The proof the proxy checks, read by each agent as it connects
            assertEquals("ATLASSIAN_MCP_AUTH", server.bearerTokenEnv());

            var setup = new YamlToolSetup(def);
            assertEquals(List.of(), new ProofCarriers(List.of(setup)).warnings(),
                    "credential injection must not be disabled -- declare proxy.placeholders");
        }
    }

    @Test
    void parseFeatureField() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: gated-tool
                feature: openai
                run:
                  - echo hello
                """));
        assertEquals("openai", def.getFeature());
    }

    @Test
    void featureDefaultsToNull() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: ungated-tool
                run:
                  - echo hello
                """));
        assertNull(def.getFeature());
    }

    @Test
    void blankFeatureNormalizesToNull() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: blank-feature
                feature: ""
                run:
                  - echo hello
                """));
        assertNull(def.getFeature());
    }

    @Test
    void parseProxyEntries() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: test-proxy
                proxy:
                  configuration:
                    api-key:
                      description: API key for example
                      secret: true
                    token:
                      config-path: "some.config.path"
                      secret: true
                  auth:
                    - domains:
                        - api.example.com
                      type: bearer
                      token: "${api-key}"
                    - domains:
                        - "*.example.com"
                      type: bearer
                      token: "${token}"
                """));
        var proxy = def.getProxy();
        assertNotNull(proxy);
        assertEquals(2, proxy.getAuth().size());

        var first = proxy.getAuth().get(0);
        assertEquals(List.of("api.example.com"), first.getDomains());
        assertEquals("bearer", first.getType());
        assertEquals("${api-key}", first.getToken());

        assertTrue(proxy.getConfiguration().get("api-key").isSecret());
        assertEquals("API key for example", proxy.getConfiguration().get("api-key").getDescription());
        assertFalse(proxy.getConfiguration().get("api-key").isSelfResolving());

        assertEquals("some.config.path", proxy.getConfiguration().get("token").getConfigPath());
        assertTrue(proxy.getConfiguration().get("token").isSelfResolving());
    }

    @Test
    void parseProxyBasicAuth() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: basic-auth-tool
                proxy:
                  configuration:
                    password:
                      config-path: "some.token"
                      secret: true
                  auth:
                    - domains:
                        - example.com
                      type: basic
                      username: "x-access-token"
                      password: "${password}"
                """));
        var proxy = def.getProxy();
        var ae = proxy.getAuth().get(0);
        assertEquals("basic", ae.getType());
        assertEquals("x-access-token", ae.getUsername());
        assertEquals("${password}", ae.getPassword());
        assertTrue(proxy.getConfiguration().get("password").isSelfResolving());
    }

    @Test
    void parseProxyHeaderAuth() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: header-auth-tool
                proxy:
                  configuration:
                    api-key:
                      config-path: "ibm.apiKey"
                      secret: true
                  auth:
                    - domains:
                        - api.ibm.com
                      type: header
                      name: Authorization
                      value: "Apikey ${api-key}"
                """));
        var ae = def.getProxy().getAuth().get(0);
        assertEquals("header", ae.getType());
        assertEquals("Authorization", ae.getName());
        assertEquals("Apikey ${api-key}", ae.getValue());
    }

    @Test
    void hasBuildStepsReturnsFalseForProxyOnly() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: proxy-only
                proxy:
                  configuration:
                    token:
                      config-path: "example.token"
                  auth:
                    - domains:
                        - api.example.com
                      type: bearer
                      token: "${token}"
                """));
        assertFalse(def.hasBuildSteps());
    }

    @Test
    void hasBuildStepsReturnsTrueWhenPackagesPresent() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: build-tool
                packages:
                  - curl
                proxy:
                  auth:
                    - domains:
                        - api.example.com
                      type: bearer
                      token: "${token}"
                """));
        assertTrue(def.hasBuildSteps());
    }

    @Test
    void proxyEntriesAffectFingerprint() throws Exception {
        var a = ToolDef.loadFromStream(toStream("""
                name: test
                proxy:
                  auth:
                    - domains:
                        - a.example.com
                      type: bearer
                      token: "${t}"
                """));
        var b = ToolDef.loadFromStream(toStream("""
                name: test
                proxy:
                  auth:
                    - domains:
                        - b.example.com
                      type: bearer
                      token: "${t}"
                """));
        assertNotEquals(a.contentFingerprint(), b.contentFingerprint());
    }

    @Test
    void parseProxyConfigEntryType() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: confirm-tool
                proxy:
                  configuration:
                    license:
                      config-path: "tool.licenseAccepted"
                      type: confirm
                      description: Accept license terms
                    api-key:
                      config-path: "tool.apiKey"
                      secret: true
                  auth:
                    - domains:
                        - api.example.com
                      type: bearer
                      token: "${api-key}"
                """));
        var proxy = def.getProxy();
        assertTrue(proxy.getConfiguration().get("license").isConfirm());
        assertFalse(proxy.getConfiguration().get("api-key").isConfirm());
        assertEquals("string", proxy.getConfiguration().get("api-key").getType());
    }

    @Test
    void parseProxyConfigEntryHelp() throws Exception {
        var def = ToolDef.loadFromStream(toStream("""
                name: help-tool
                proxy:
                  configuration:
                    api-key:
                      config-path: "tool.apiKey"
                      secret: true
                      help:
                        - "To create an API key:"
                        - "  1. Go to https://example.com/keys"
                        - "  2. Click 'Create key'"
                  auth:
                    - domains:
                        - api.example.com
                      type: bearer
                      token: "${api-key}"
                """));
        var help = def.getProxy().getConfiguration().get("api-key").getHelp();
        assertEquals(3, help.size());
        assertEquals("To create an API key:", help.get(0));
        assertEquals("  2. Click 'Create key'", help.get(2));
    }

    private static ByteArrayInputStream toStream(String yaml) {
        return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    }
}
