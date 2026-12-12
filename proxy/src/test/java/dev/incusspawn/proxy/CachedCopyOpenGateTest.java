package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A cached Maven, Gradle or npm copy is opened for a serve only through
 * {@link VerifiedArtifactStore#openForServe}, which opens it and checks it is still the copy its
 * caller judged, in one place (#3166). The same race was fixed three times, once per serve path,
 * before that rule had one home (#3109, #3126, #3165). The compiler cannot keep a new open out, so
 * this test does: in the proxy's main sources, a file is opened as a channel or a stream only in
 * {@link VerifiedArtifactStore}, in {@link CachedFile} (the opener itself), and at the call sites
 * {@link #ALLOWED} names, each with why it is not an artifact store copy. A whole-file read
 * ({@code Files.readAllBytes}, {@code readString}) is not checked: the proxy reads the small files
 * beside a copy that way. A count that no longer matches fails too, so the list only shrinks.
 */
class CachedCopyOpenGateTest {

    /**
     * Every way the proxy opens a file: through {@link CachedFile} (its methods, a method reference
     * to them, or its opener fields), a {@code FileChannel}, Vert.x's file system, {@code sendFile} or a stream.
     */
    static final Pattern OPENS_A_FILE = Pattern.compile(
            "\\bopenHere\\s*\\(|\\bCachedFile\\s*::\\s*open|\\bCachedFile\\s*\\.\\s*(?:open|READ|opener)\\b"
                    + "|\\bFileChannel\\s*\\.\\s*open\\s*\\("
                    + "|\\bnewByteChannel\\s*\\(|\\bfileSystem\\s*\\(\\s*\\)\\s*\\.\\s*open\\s*\\(|\\bsendFile\\s*\\("
                    + "|\\bnewInputStream\\s*\\(|\\bnew\\s+(?:FileInputStream|RandomAccessFile)\\s*\\("
                    + "|\\bAsynchronousFileChannel\\s*\\.\\s*open\\s*\\(");

    private static final Path SOURCES = Path.of("src/main/java/dev/incusspawn/proxy");

    /** Files that may open anything: the store that owns the rule, and the opener it goes through. */
    private static final Set<String> OWNERS = Set.of("VerifiedArtifactStore.java", "CachedFile.java");

    /** A call allowed to open a file outside the store: how many lines make it, and why it is not an artifact copy. */
    record Allowed(int lines, String why) {}

    /**
     * Each other open, by file and the text of its call. The count is exact, so a second line making the
     * same call, a serve of an artifact copy among them, fails as a stray until it is listed with its reason.
     */
    static final Map<String, Map<String, Allowed>> ALLOWED = Map.of(
            "ArtifactCacheHandler.java", Map.of(
                    "CachedFile.openHere(blobFile)", new Allowed(1,
                            "an OCI blob, named by its digest and committed only when its bytes hash to it, so no confirmation replaces or evicts it"),
                    "CachedFile.open(vertx, ManifestCache.copy(digest))", new Allowed(1,
                            "an OCI manifest, named by its digest in ManifestCache, served only after the registry confirmed it"),
                    "vertx.fileSystem().open(temp.toString(),", new Allowed(1,
                            "writes a download's temp file, before it is verified and committed"),
                    "Files.newInputStream(file);", new Allowed(1,
                            "gunzips a download's temp file, before it is verified and committed")),
            "ConfirmedCacheHandler.java", Map.of(
                    "CachedFile.open(vertx, copy.body())", new Allowed(1,
                            "the confirmed cache's own store, one immutable file per ETag, never rewritten in place"),
                    "vertx.fileSystem().open(temp.toString(),", new Allowed(1,
                            "writes a fill's temp file")),
            "Sidecar.java", Map.of(
                    "Files.newInputStream(file)", new Allowed(1,
                            "hashes a file to verify or confirm it, never to serve it")),
            "SpoolStore.java", Map.of(
                    "vertx.fileSystem().open(path, options)", new Allowed(1,
                            "a request body held for a retry, not a cache")));

    @Test
    void cachedCopiesAreOpenedOnlyThroughTheStore() throws IOException {
        var strays = new StringBuilder();
        var miscounted = new StringBuilder();
        for (var source : sources().entrySet()) {
            var name = source.getKey();
            if (OWNERS.contains(name)) continue;
            var allowed = ALLOWED.getOrDefault(name, Map.of());
            var lines = source.getValue();
            var counts = new TreeMap<String, Integer>();
            for (var line : opens(lines)) {
                var text = lines.get(line - 1);
                var call = allowed.keySet().stream().filter(text::contains).findFirst();
                if (call.isPresent()) {
                    counts.merge(call.get(), 1, Integer::sum);
                } else {
                    strays.append(name).append(':').append(line).append(": ").append(text.strip()).append('\n');
                }
            }
            for (var entry : new TreeMap<>(allowed).entrySet()) {
                int found = counts.getOrDefault(entry.getKey(), 0);
                if (found != entry.getValue().lines()) {
                    miscounted.append(name).append(": ").append(entry.getKey()).append(" on ").append(found)
                            .append(" lines, listed for ").append(entry.getValue().lines()).append('\n');
                }
            }
        }
        assertEquals("", strays.toString(),
                "open a cached artifact for a serve through VerifiedArtifactStore.openForServe, which checks it is"
                        + " still the copy judged; any other file goes in ALLOWED with why it is not one");
        assertEquals("", miscounted.toString(),
                "an allowed call is listed for the lines that make it: a new one is a stray until it is listed with"
                        + " why it is not an artifact copy, and one that no longer occurs is dropped");
    }

    @Test
    void everyListedFileStillExists() throws IOException {
        var sources = sources();
        var gone = new StringBuilder();
        for (var file : new TreeMap<>(ALLOWED).keySet()) {
            if (!sources.containsKey(file)) gone.append(file).append('\n');
        }
        assertEquals("", gone.toString(), "drop these from ALLOWED: the files are gone");
    }

    @Test
    void theGateSeesEveryWayToOpenAFile() {
        var source = List.of(
                "var a = CachedFile.openHere(artifact);",
                "CachedFile.open(vertx, artifact)",
                "FileChannel.open(artifact, StandardOpenOption.READ)",
                "Files.newByteChannel(artifact)",
                "vertx.fileSystem().open(artifact.toString(), options)",
                "resp.sendFile(artifact.toString())",
                "Files.newInputStream(artifact)",
                "new FileInputStream(artifact.toFile())",
                "AsynchronousFileChannel.open(artifact)",
                "Stream.of(artifact).map(CachedFile::openHere)",
                "openHere(artifact)",
                "CachedFile.READ.open(artifact)",
                "// CachedFile.openHere(in a comment)",
                "String s = \"FileChannel.open(\";",
                " * {@link CachedFile#openHere}",
                "if (c == '\"') CachedFile.openHere(artifact);");
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 16), opens(source));
    }

    /** The proxy's main sources, by file name, as lines. */
    private static Map<String, List<String>> sources() throws IOException {
        var sources = new TreeMap<String, List<String>>();
        try (var files = Files.list(SOURCES)) {
            for (var file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                sources.put(file.getFileName().toString(), Files.readAllLines(file));
            }
        }
        return sources;
    }

    /** The 1-based numbers of the lines that open a file, outside comments and string literals. */
    static List<Integer> opens(List<String> lines) {
        var found = new ArrayList<Integer>();
        var inComment = false;
        for (int i = 0; i < lines.size(); i++) {
            var code = new StringBuilder();
            var line = lines.get(i);
            for (int c = 0; c < line.length(); c++) {
                if (inComment) {
                    if (line.startsWith("*/", c)) {
                        inComment = false;
                        c++;
                    }
                } else if (line.startsWith("/*", c)) {
                    inComment = true;
                    c++;
                } else if (line.startsWith("//", c)) {
                    break;
                } else if (line.charAt(c) == '\'') {
                    // A char literal, such as '"': skipped to its closing quote
                    for (c++; c < line.length() && line.charAt(c) != '\''; c++) {
                        if (line.charAt(c) == '\\') c++;
                    }
                } else if (line.charAt(c) == '"') {
                    // A string literal: skipped to its closing quote
                    for (c++; c < line.length() && line.charAt(c) != '"'; c++) {
                        if (line.charAt(c) == '\\') c++;
                    }
                    code.append("\"\"");
                } else {
                    code.append(line.charAt(c));
                }
            }
            if (OPENS_A_FILE.matcher(code).find()) found.add(i + 1);
        }
        return found;
    }
}
