package dev.incusspawn.command;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.Platform;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.config.Printed;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.SecretRegistry;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.proxy.ProxyService;

import dev.incusspawn.util.RollingLog;
import dev.incusspawn.util.Subprocess;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Assembles the {@code isx doctor --bundle} support archive.
 *
 * <p>Every file goes in through {@link #add}, which redacts before keeping it and tallies what
 * it removed. That single funnel is the design: a collector added later cannot leak a
 * credential by forgetting to scrub, because there is no other way into the archive, nor into
 * what {@code isx doctor --explain} sends to the AI Help account.
 *
 * <p>The config is redacted structurally by {@link SecretRedactor#redactConfig} -- the
 * secret locations come from the tool declarations, so a new credential-bearing tool is
 * covered the day it is declared. The values that redaction removed are then scrubbed out
 * of every other file, which is how a token that leaked into a log line gets caught.
 */
final class SupportBundle {

    /** Where a user should send the archive, printed after it is written. */
    static final String ISSUE_URL = "https://github.com/Sanne/incus-spawn/issues";

    static final int LOG_TAIL_LINES = 1000;
    /** The most of a log's tail kept, for lines far longer than usual. */
    static final int LOG_TAIL_BYTES = 4 * 1024 * 1024;
    /** How long tail may take: it reads the end of one local file. */
    private static final Duration TAIL_TIME = Duration.ofSeconds(30);
    /** How long tar may take to pack the bundle: a few megabytes of local files. */
    private static final Duration ARCHIVE_TIME = Duration.ofMinutes(2);
    /** The most of tar's messages kept for the error. */
    private static final int TAR_MESSAGES = 16 * 1024;

    record Result(Path archive, List<String> redactedPaths, int scrubCount, int fileCount) {}

    private final Map<String, String> secretValues;
    private final Map<String, Integer> scrubHits = new LinkedHashMap<>();
    private final Map<String, String> files = new LinkedHashMap<>();
    private List<String> redactedPaths = List.of();

    SupportBundle(Map<String, String> secretValues) {
        this.secretValues = secretValues;
    }

    /**
     * Collect diagnostics, every file scrubbed by {@link #add}, and hold them in memory: the
     * archive and {@code isx doctor --explain} both read {@link #files}, so the model is sent
     * exactly what an issue attachment would carry.
     *
     * @param config the loaded config, redacted structurally into the bundle
     * @param findingsText the rendered doctor findings
     * @param findingsJson the same findings, machine-readable
     * @param cachedInstances the instance listing doctor's checks read, or null to ask Incus for it
     * @param cachedProxyHealth what the proxy answered doctor's checks, or null to ask it
     */
    static SupportBundle collect(SpawnConfig config, String findingsText, String findingsJson,
                                 io.hyperfoil.tools.jjq.value.JqValue cachedInstances,
                                 ProxyHealthCheck.CheckResult cachedProxyHealth) {
        // The CLI already holds a loaded tool set, trusted definitions included; going through
        // it avoids a second scan of every tool directory just to learn where secrets live.
        var redaction = SecretRedactor.redactConfig(config,
                SecretRegistry.locations(RuntimeServices.toolDefLoader()));
        var bundle = new SupportBundle(redaction.secretValues());
        bundle.redactedPaths = redaction.redactedPaths();

        bundle.add("findings.txt", findingsText);
        bundle.add("findings.json", findingsJson);
        bundle.add("versions.txt", collectVersions());
        bundle.add("proxy.log", logTail(Environment.proxyLogFile()));
        bundle.addClientLog();
        if (Platform.isMacOS()) {
            bundle.add("vm.log", logTail(Environment.vmLogFile()));
            bundle.add("isx-vm.log", logTail(Environment.launcherLogFile()));
            bundle.add("proxy-service.log", logTail(Environment.proxyServiceLogFile()));
        }
        bundle.add("proxy-status.txt", collectProxyStatus(cachedProxyHealth));
        bundle.add("instances.json", collectInstances(cachedInstances));
        bundle.add("service-status.txt", collectServiceStatus());
        // The config is already redacted structurally; it still goes through the funnel
        // so its own markers are counted consistently with everything else.
        bundle.add("config-sanitized.yaml", redaction.yaml());
        bundle.add("mcp.yaml", collectMcpPolicy(config));

        bundle.add("REDACTIONS.txt", bundle.redactionManifest(redaction.redactedPaths()));
        bundle.add(README, readme());
        return bundle;
    }

    /**
     * The client log's tail. Right after a rollover the current file holds a few lines, so the
     * file before it makes up the rest, and only then: an older file's lines would otherwise ride
     * along in every bundle and every {@code --explain} request.
     */
    void addClientLog() {
        var current = logTail(Environment.clientLogFile());
        int missing = LOG_TAIL_LINES - (int) current.forParsing().lines().count();
        var previous = RollingLog.older(Environment.clientLogFile(), 1);
        // The older lines first: --explain sends the files in this order, so the model reads them in time
        if (missing > 0 && Files.exists(previous)) {
            add("client.log.1", logTail(previous, missing));
        }
        add("client.log", current);
    }

    /** The name of the archive's guide for a person, which {@code --explain} leaves out. */
    static final String README = "README.txt";

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", java.util.Locale.ROOT);

    /** Write the files into a tar.gz and return what was written and what was withheld. */
    Result writeArchive() throws Exception {
        var timestamp = LocalDateTime.now().format(STAMP);
        var dir = Files.createTempDirectory("isx-doctor-");
        try {
            for (var file : files.entrySet()) {
                Files.writeString(dir.resolve(file.getKey()), file.getValue());
            }
            var archive = Environment.vmStateDir().resolve("isx-doctor-" + timestamp + ".tar.gz");
            Files.createDirectories(archive.getParent());
            archiveDirectory(dir, archive);
            return new Result(archive, redactedPaths, scrubCount(), files.size());
        } finally {
            HostFile.delete(dir).madeHere().treeQuietly();
        }
    }

    /** The only way into the bundle: scrub, tally, keep. */
    void add(String name, String content) {
        files.put(name, scrub(content));
    }

    /** {@link #add} for a log's tail: what its cut fell in goes once all of it is scrubbed. */
    void add(String name, Printed log) {
        files.put(name, log.scrubbedBy(this::scrub));
    }

    private String scrub(String content) {
        var scrubbed = SecretRedactor.scrubText(content, secretValues);
        scrubbed.hits().forEach((label, count) -> scrubHits.merge(label, count, Integer::sum));
        return scrubbed.text();
    }

    /** Every file as {@link #add} scrubbed it, by name, in the order they were added. */
    Map<String, String> files() {
        return Collections.unmodifiableMap(files);
    }

    Map<String, Integer> scrubHits() {
        return Map.copyOf(scrubHits);
    }

    private int scrubCount() {
        return scrubHits.values().stream().mapToInt(Integer::intValue).sum();
    }

    String redactionManifest(List<String> redactedPaths) {
        var sb = new StringBuilder();
        sb.append("""
                Redactions applied to this bundle
                ================================

                Credentials are removed two ways. config-sanitized.yaml is redacted
                structurally: the config is serialized and the values at known secret
                locations are replaced before anything is written, so it does not depend on a
                secret looking the way we expected. Every other file is scrubbed for the
                exact values that redaction removed, plus well-known credential shapes.

                A removed value is replaced by a marker naming the key, for example
                <isx:redacted:github.token>. An empty value in config-sanitized.yaml means
                the key was genuinely unset, not that it was redacted.

                """);

        sb.append("Config keys redacted (").append(redactedPaths.size()).append("):\n");
        if (redactedPaths.isEmpty()) {
            sb.append("  (none were configured)\n");
        } else {
            redactedPaths.forEach(path -> sb.append("  ").append(path).append('\n'));
        }

        sb.append("\nValues scrubbed from the other files:\n");
        if (scrubHits.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            scrubHits.forEach((label, count) -> sb.append("  ").append(label)
                    .append(": ").append(count).append('\n'));
        }

        sb.append("""

                Scrubbing the logs is a second line of defence, not the mechanism, and it can
                only catch what it recognises. Please skim the archive before sharing it.
                """);
        return sb.toString();
    }

    private static String readme() {
        return """
                isx doctor support bundle
                =========================

                Generated by 'isx doctor --bundle'. Contents:

                  findings.txt          doctor findings, as printed in the terminal
                  findings.json         the same findings, machine-readable
                  versions.txt          isx, Incus, OS and Java versions
                  proxy.log             tail of the MITM proxy log
                  client.log.1          the client log before client.log, when that is short
                  client.log            tail of the isx client log
                  vm.log                tail of the appliance VM console (macOS only)
                  proxy-service.log     tail of the proxy service log (macOS only)
                  proxy-status.txt      proxy health, CA fingerprint, DNS state
                  instances.json        instance list and configuration
                  service-status.txt    platform and proxy service state
                  config-sanitized.yaml config.yaml with every credential redacted
                  mcp.yaml              the isx mcp policy as isx reads it, or why it cannot
                  REDACTIONS.txt        what was removed, and how

                Credentials have been removed; REDACTIONS.txt says what was taken out and
                how. Host paths, instance names and log lines remain, and may name your
                projects -- so skim this before attaching it to an issue at
                %s.
                """.formatted(ISSUE_URL);
    }

    // ---- Collectors ----

    /** The policy as parsed, so only the keys isx knows reach the bundle; it holds no credentials. */
    static String collectMcpPolicy() {
        return collectMcpPolicy(SpawnConfig.load());
    }

    static String collectMcpPolicy(SpawnConfig config) {
        try {
            var policy = McpConfig.load();
            var legacy = McpConfig.legacySectionNotice(config);
            return (legacy == null ? "" : "# " + legacy + "\n") + (Files.notExists(McpConfig.file())
                    ? "# no " + McpConfig.FILE_NAME + ": isx mcp approves no templates\n"
                    : Jjq.toYaml(policy));
        } catch (McpConfig.Invalid e) {
            return "# " + e.getMessage() + "\n";
        } catch (RuntimeException e) {
            // One optional file must not cost the user the whole bundle.
            return "# could not read " + McpConfig.FILE_NAME + ": " + e.getMessage() + "\n";
        }
    }

    private static String collectVersions() {
        var info = BuildInfo.instance();
        var sb = new StringBuilder();
        sb.append("isx version: ").append(info.displayVersion()).append("\n");
        sb.append("isx git SHA: ").append(info.gitSha()).append("\n");
        sb.append("isx runtime: ").append(info.runtime()).append("\n");
        sb.append("Incus server: ").append(info.incusServer()).append("\n");
        sb.append("OS: ").append(System.getProperty("os.name")).append(" ")
                .append(System.getProperty("os.version")).append("\n");
        sb.append("Arch: ").append(System.getProperty("os.arch")).append("\n");
        sb.append("Java: ").append(System.getProperty("java.version", "n/a")).append("\n");
        return sb.toString();
    }

    private static String collectProxyStatus(ProxyHealthCheck.CheckResult cached) {
        var sb = new StringBuilder();
        try {
            var checked = cached != null ? cached : ProxyHealthCheck.checkWithInfo(RuntimeServices.incus());
            sb.append("Status: ").append(checked.status().name()).append("\n");
            var info = checked.info();
            if (info != null) {
                sb.append("Version: ").append(info.displayVersion()).append("\n");
                sb.append("Git SHA: ").append(info.gitSha()).append("\n");
                sb.append("Runtime: ").append(info.runtime()).append("\n");
                sb.append("CA fingerprint: ").append(info.caFingerprint()).append("\n");
                sb.append("DNS configured: ").append(info.dnsConfigured()).append("\n");
            }
        } catch (Exception e) {
            sb.append("Error: ").append(e.getMessage()).append("\n");
        }
        return sb.toString();
    }

    private static String collectInstances(io.hyperfoil.tools.jjq.value.JqValue cached) {
        try {
            var listing = cached != null ? cached : RuntimeServices.incus().listJsonConfig();
            return listing == null ? "[]" : listing.toJsonString();
        } catch (Exception e) {
            return "[]";
        }
    }

    private static String collectServiceStatus() {
        var sb = new StringBuilder();
        sb.append("Platform: ").append(Platform.isMacOS() ? "macOS" : "Linux").append("\n");
        sb.append("Service installed: ").append(ProxyService.isInstalled()).append("\n");
        sb.append("Service active: ").append(ProxyService.isActive()).append("\n");
        return sb.toString();
    }

    /**
     * Last {@value #LOG_TAIL_LINES} lines of a log. {@code proxy.log} is never rotated, so on
     * a long-lived install it is an unbounded append log -- reading it whole to keep the last
     * thousand lines costs hundreds of milliseconds per file and scales with uptime, exactly
     * for the user most likely to be filing a bundle. {@code tail} seeks instead, and the
     * archive already depends on {@code tar}; the in-process read stays as the fallback.
     */
    private static Printed logTail(Path src) {
        return logTail(src, LOG_TAIL_LINES);
    }

    /** The last {@code lines} lines of a log, read with one more, which says whether it is longer. */
    private static Printed logTail(Path src, int lines) {
        try {
            if (!Files.exists(src)) {
                return Printed.of("(file not found: " + src + ")\n");
            }
            var tailed = runTail(src, lines + 1);
            return (tailed != null ? tailed : Printed.of(readTail(src, lines + 1))).asLastLines(lines);
        } catch (Exception e) {
            return Printed.of("(could not read: " + e.getMessage() + ")\n");
        }
    }

    /** Null when {@code tail} is unavailable or fails, so the caller can fall back. */
    private static Printed runTail(Path src, int lines) {
        // Past the limit the end of the log is kept, which is the part a bundle is for
        var outcome = Subprocess.command(List.of("tail", "-n", String.valueOf(lines), src.toString()))
                .timeout(TAIL_TIME).noInput().capture(LOG_TAIL_BYTES, 0).run();
        return outcome instanceof Subprocess.Outcome.Exited e && e.code() == 0 ? e.out().stdout() : null;
    }

    private static String readTail(Path src, int lines) throws IOException {
        var tail = new ArrayDeque<String>(lines);
        try (var reader = Files.newBufferedReader(src)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (tail.size() == lines) tail.removeFirst();
                tail.addLast(line);
            }
        }
        return String.join("\n", tail) + "\n";
    }

    // ---- Archive ----

    private static void archiveDirectory(Path dir, Path archive) throws IOException {
        var exited = Subprocess.command(List.of("tar", "czf", archive.toString(), "-C", dir.toString(), "."))
                .timeout(ARCHIVE_TIME).noInput().merged(TAR_MESSAGES).run().orThrow(why -> new IllegalStateException("tar " + why));
        if (exited.code() != 0) {
            throw new IOException("tar failed: " + exited.out().stdout());
        }
    }
}
