package dev.incusspawn;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The host-wsl jobs install a distribution's own WSL image on a Windows runner, pinned by URL and
 * the publisher's SHA-256 in {@code scripts/wsl-images.env}, each leg naming its image by prefix. A
 * pin is only as good as its pairing: a URL that names one release of the image (a moving name
 * would change under the checksum), one checksum per image checked on every run, a cache keyed by
 * that checksum, and every leg on the native binaries the build jobs upload.
 */
class HostWslWorkflowTest {

    private static final Path WORKFLOW = Path.of("../.github/workflows/test-integration.yml");
    private static final Path PINS = Path.of("../scripts/wsl-images.env");

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    /** Fedora's WSL image of one release, whose compose the file name carries. */
    private static final Pattern FEDORA_IMAGE = Pattern.compile(
            "https://download\\.fedoraproject\\.org/pub/fedora/linux/releases/(\\d+)/Container/x86_64/images/"
                    + "Fedora-WSL-Base-\\1-\\d+\\.\\d+\\.x86_64\\.wsl");
    /** Ubuntu's WSL image of one point release, whose directory the file name repeats. */
    private static final Pattern UBUNTU_IMAGE = Pattern.compile(
            "https://releases\\.ubuntu\\.com/(\\d+\\.\\d+(?:\\.\\d+)?)/ubuntu-\\1-wsl-amd64\\.wsl");

    private static JqValue job() throws IOException {
        var job = JqYaml.parse(Files.readString(WORKFLOW)).path("jobs").path("host-wsl");
        assertFalse(job.isNull(), "test-integration.yml has no host-wsl job");
        return job;
    }

    private static List<JqValue> legs() throws IOException {
        return job().path("strategy").path("matrix").path("include").asList();
    }

    private static Map<String, String> pins() throws IOException {
        var pins = new HashMap<String, String>();
        for (var line : Files.readAllLines(PINS)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var eq = line.indexOf('=');
            assertTrue(eq > 0, "not a NAME=value line in wsl-images.env: " + line);
            assertNull(pins.put(line.substring(0, eq), line.substring(eq + 1)), "pinned twice: " + line);
        }
        return pins;
    }

    @Test
    void fedoraAndUbuntuAreLegs() throws IOException {
        var shapes = legs().stream().map(leg -> leg.pathText("shape", "")).toList();
        assertEquals(List.of("fedora", "ubuntu"), shapes);
    }

    @Test
    void everyLegPinsOneReleaseOfItsImageToOneChecksum() throws IOException {
        var pins = pins();
        var pinned = new ArrayList<String>();
        for (var leg : legs()) {
            var shape = leg.pathText("shape", "");
            var image = leg.pathText("image", "");
            assertFalse(image.isEmpty(), shape + " names no image");
            var url = pins.get(image + "_IMAGE_URL");
            var sha = pins.get(image + "_IMAGE_SHA256");
            assertNotNull(url, shape + ": no " + image + "_IMAGE_URL in wsl-images.env");
            assertNotNull(sha, shape + ": no " + image + "_IMAGE_SHA256 in wsl-images.env");
            assertTrue(SHA256.matcher(sha).matches(), shape + ": image_sha256 is not 64 hex digits: " + sha);
            var expected = shape.equals("fedora") ? FEDORA_IMAGE : UBUNTU_IMAGE;
            assertTrue(expected.matcher(url).matches(), shape + ": not one release of its distribution's WSL image: " + url);
            pinned.add(image + "_IMAGE_URL");
            pinned.add(image + "_IMAGE_SHA256");
        }
        assertEquals(pins.keySet(), new HashSet<>(pinned), "wsl-images.env pins an image no leg installs");
    }

    @Test
    void theImageIsCheckedAgainstItsPinAndCachedByIt() throws IOException {
        var restoreKeys = new ArrayList<String>();
        var saves = new ArrayList<JqValue>();
        var fetches = new ArrayList<String>();
        for (var step : job().path("steps").asList()) {
            var uses = step.pathText("uses", "");
            if (uses.startsWith("actions/cache/restore@")) restoreKeys.add(step.path("with").pathText("key", ""));
            if (uses.startsWith("actions/cache/save@")) saves.add(step);
            assertFalse(uses.startsWith("actions/cache@"), "a cache step that saves from any branch");
            var run = step.pathText("run", "");
            if (run.contains("fetch_pinned")) fetches.add(run);
        }
        assertEquals(List.of("wsl-image-${{ env.IMAGE_SHA256 }}"), restoreKeys);
        assertEquals(1, fetches.size(), "the image is downloaded by one fetch_pinned");
        assertTrue(fetches.get(0).contains("fetch_pinned \"$IMAGE_URL\" \"$IMAGE_SHA256\" "), fetches.get(0));
        assertEquals(1, saves.size());
        assertTrue(saves.get(0).pathText("if", "").contains("github.ref == 'refs/heads/main'"), "only main saves the image");
    }

    @Test
    void theLegsRunTheNativeBinariesTheBuildJobsUpload() throws IOException {
        var jobs = JqYaml.parse(Files.readString(WORKFLOW)).path("jobs");
        var uploaded = new ArrayList<String>();
        for (var build : List.of("build-native-cli", "build-native-proxy")) {
            for (var step : jobs.path(build).path("steps").asList()) {
                var name = step.path("with").pathText("name", "");
                if (step.pathText("uses", "").contains("upload-artifact")) uploaded.add(name);
            }
        }
        var downloaded = new ArrayList<String>();
        for (var step : job().path("steps").asList()) {
            if (step.pathText("uses", "").startsWith("actions/download-artifact@")) {
                downloaded.add(step.path("with").pathText("name", ""));
            }
        }
        assertEquals(List.of("isx-native-cli", "isx-native-proxy"), downloaded);
        assertTrue(uploaded.containsAll(downloaded), "the build jobs upload " + uploaded + ", not " + downloaded);
        var needs = job().path("needs").asList().stream().map(JqValue::asText).toList();
        assertEquals(List.of("build-native-cli", "build-native-proxy"), needs);
    }
}
