package dev.incusspawn.tool;

import dev.incusspawn.config.ImageDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CI restores isx's base images into the file {@link DownloadCache} looks for them in, which
 * {@code .github/scripts/base-image.sh} works out from {@code minimal.yaml} on its own (#3795). Were
 * the two to name different files, the restored copy would never be used, and every job would still
 * pass by downloading the image, until GitHub's next outage.
 */
class BaseImageCacheScriptTest {

    private static final Path SCRIPT = Path.of("../.github/scripts/base-image.sh").toAbsolutePath();

    @ParameterizedTest
    @CsvSource({"container, x86_64", "container, aarch64", "vm, x86_64", "vm, aarch64"})
    void theScriptNamesTheFileTheDownloadCacheReads(String kind, String arch) throws Exception {
        var minimal = ImageDef.loadBuiltinByName("tpl-minimal");
        var vm = kind.equals("vm");
        var url = ImageDef.resolveImageUrl(vm ? minimal.getVmImageUrl() : minimal.getImageUrl(), minimal.getImageTag(), arch);
        var sha256 = (vm ? minimal.getVmImageSha256() : minimal.getImageSha256()).get(arch);

        var result = run(kind, arch);

        assertEquals(0, result.exitCode, result.output);
        assertEquals("""
                url=%s
                sha256=%s
                key=base-image-%s
                file=/home/x/.cache/incus-spawn/downloads/%s
                """.formatted(url, sha256, sha256, DownloadCache.cacheFilename(url)), result.output);
    }

    @Test
    void anArchWithoutAPinFails() throws Exception {
        var result = run("container", "riscv64");
        assertNotEquals(0, result.exitCode, result.output);
        assertFalse(result.output.contains("file="), result.output);
    }

    private static Result run(String... args) throws Exception {
        var command = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("HOME", "/home/x");
        var process = builder.start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the script hung:\n" + output);
        return new Result(process.exitValue(), output);
    }

    private record Result(int exitCode, String output) {}
}
