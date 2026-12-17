package dev.incusspawn.tool;

import dev.incusspawn.util.HostFile;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

import dev.incusspawn.Environment;
import dev.incusspawn.RuntimeConstants;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.util.BuildOutput;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Discovery and host-side caching of skills from an unpinned catalog. */
public class SkillsCache {
    private static final String API = "https://api.github.com";
    private static final Pattern MARKER = Pattern.compile("(?:skills/(?:[^/]+/)?)?([^/]+)/SKILL\\.md");
    private final Path cacheDir;
    private final String api;
    private final PinnedSkills downloader;

    public SkillsCache() {
        this(RuntimeConstants.SKILLS_CACHE_DIR, API, "https://raw.githubusercontent.com");
    }

    SkillsCache(Path cacheDir, String api, String raw) {
        this.cacheDir = cacheDir;
        this.api = api;
        this.downloader = new PinnedSkills(cacheDir, api, raw);
    }

    static void discover(Map<String, String> dirs, String path) throws IOException {
        var match = MARKER.matcher(path);
        if (!match.matches()) return;
        if (PinnedSkills.pathProblem(path) != null) throw new IOException("Unsafe skill path: " + path);
        var name = match.group(1);
        var dir = path.substring(0, path.lastIndexOf('/'));
        var earlier = dirs.putIfAbsent(name, dir);
        if (earlier != null) throw new IOException("Skill '" + name + "' appears in both " + earlier + " and " + dir);
    }

    public Map<String, Path> fetch(String repo, String selected, HttpClient http) throws IOException, InterruptedException {
        if (PinnedSkills.repoProblem(repo) != null) throw new IOException("Invalid GitHub repository: " + repo);
        var root = cacheDir.resolve(repo).resolve(".catalog-v2");
        for (var branch : List.of("main", "master")) {
            String json;
            try {
                json = tree(repo, branch, root, http);
            } catch (IOException e) {
                // A master-only repository has no cached main tree when the host goes offline.
                if (branch.equals("main") && Files.isRegularFile(root.resolve("master.json"))) continue;
                throw e;
            }
            if (json == null) continue;
            var separator = json.indexOf('\n');
            var commit = json.substring(0, separator);
            var document = Jjq.parseForeign(json.substring(separator + 1), "GitHub's tree of " + repo);
            var tree = PinnedSkills.parseTree(document, repo);
            var treeId = document.pathText("sha", "");
            if (PinnedSkills.commitProblem(treeId) != null) throw new IOException("Invalid tree ID for " + repo);
            var dirs = new LinkedHashMap<String, String>();
            var markers = new TreeSet<String>();
            for (var entry : tree) {
                if (entry.type().equals("blob") && MARKER.matcher(entry.path()).matches()) markers.add(entry.path());
            }
            for (var marker : markers) {
                if (!insideAnotherSkill(marker, markers)) discover(dirs, marker);
            }
            if (dirs.isEmpty()) continue;
            if (selected != null && !dirs.containsKey(selected)) throw new IOException("No skill '" + selected + "' in " + repo);
            var files = new LinkedHashMap<String, Path>();
            var budget = new long[]{PinnedSkills.MAX_PACK_BYTES};
            for (var name : selected == null ? dirs.keySet() : List.of(selected)) {
                var target = root.resolve(treeId).resolve(name);
                if (!Files.isRegularFile(target.resolve("SKILL.md"))) {
                    downloader.stage(repo, commit, repo + " on " + branch, dirs.get(name), tree, target, http, budget);
                }
                files.put(name, target);
            }
            return files;
        }
        throw new IOException("No SKILL.md files found in " + repo);
    }

    private static boolean insideAnotherSkill(String marker, Set<String> markers) {
        var skillSlash = marker.lastIndexOf('/');
        for (int slash = marker.indexOf('/'); slash < skillSlash; slash = marker.indexOf('/', slash + 1)) {
            if (markers.contains(marker.substring(0, slash) + "/SKILL.md")) return true;
        }
        return false;
    }

    /** Publish the tree and its validator together. The tree ID keys complete, verified skill directories. */
    private String tree(String repo, String branch, Path root, HttpClient http) throws IOException, InterruptedException {
        var cached = root.resolve(branch + ".json");
        var previous = Files.isRegularFile(cached) ? Files.readString(cached) : null;
        var request = request(repo, "/git/ref/heads/" + branch);
        var newline = previous == null ? -1 : previous.indexOf('\n');
        if (newline > 0) request.header("If-None-Match", previous.substring(0, newline));
        HttpResponse<byte[]> response;
        String snapshot;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 304 && previous != null) return previous.substring(newline + 1);
            if (response.statusCode() == 404) return null;
            requireSuccess(response, repo);
            io.hyperfoil.tools.jjq.value.JqValue ref;
            try {
                ref = Jjq.parseForeign(response.body(), "GitHub's ref for " + branch).path("object");
            } catch (IllegalArgumentException e) {
                // Malformed or not UTF-8: a failed refresh like any other, so a cached tree still serves
                throw new IOException(e.getMessage(), e);
            }
            var commit = ref.pathText("sha", "");
            if (!"commit".equals(ref.pathText("type", "")) || PinnedSkills.commitProblem(commit) != null) {
                throw new IOException("Invalid branch commit for " + repo);
            }
            var tree = http.send(request(repo, "/git/trees/" + commit + "?recursive=1").build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            requireSuccess(tree, "tree for " + commit);
            // Decoded strictly, as the ref is parsed: invalid UTF-8 is refused, never read as U+FFFD
            snapshot = commit + "\n" + java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(tree.body()));
        } catch (IOException e) {
            if (previous == null) throw e;
            BuildOutput.warn(format("Could not refresh %s on %s, so the build uses its cached tree.", line(repo), line(branch)),
                    line(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return previous.substring(newline + 1);
        }
        Files.createDirectories(root);
        var tmp = Files.createTempFile(root, ".tree-", ".tmp");
        try {
            Files.writeString(tmp, response.headers().firstValue("ETag").orElse("") + "\n" + snapshot);
            Files.move(tmp, cached, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            HostFile.delete(tmp).madeHere().ifPresent();
        }
        return snapshot;
    }

    private static void requireSuccess(HttpResponse<?> response, String resource) throws IOException {
        int status = response.statusCode();
        if (status == 200) return;
        String reason = switch (status) {
            case 403 -> "access denied or GitHub rate limit reached";
            case 429 -> "GitHub rate limit reached";
            default -> "request failed";
        };
        throw new IOException("Could not read " + resource + " (HTTP " + status + ", " + reason + ")");
    }

    private HttpRequest.Builder request(String repo, String path) {
        var request = HttpRequest.newBuilder(URI.create(api + "/repos/" + repo + path))
                .timeout(Duration.ofSeconds(15)).header("Accept", "application/vnd.github+json");
        var token = Environment.strippedEnv("GITHUB_TOKEN");
        if (api.equals(API) && !token.isBlank()) request.header("Authorization", "Bearer " + token);
        return request;
    }
}
