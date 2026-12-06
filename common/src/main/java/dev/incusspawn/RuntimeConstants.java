package dev.incusspawn;

import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;

import java.nio.file.Path;
import java.util.List;

/**
 * Host-derived constants resolved once per process. All path fields are initialized eagerly at
 * class-load time from {@link Environment}, which means this class MUST be listed in the
 * native-image {@code --initialize-at-run-time} flag (see each module's
 * {@code resources-filtered/application.properties}) — the {@code common} counterpart of {@code RuntimeServices}
 * in the CLI.
 *
 * <p>Without that flag GraalVM resolves these paths while <em>building</em> the image and bakes
 * the result into the image heap — on Linux that is the builder container's {@code /root}, which
 * no user can read. {@link dev.incusspawn.graal.BakedHostStateFeature} fails the build if it
 * happens, and {@code .claude/rules/native-image.md} has the full rationale.
 *
 * <p>This is therefore the one place in {@code common} that may capture a host path. Everywhere
 * else, call the {@link Environment} method instead of storing its result.
 */
public final class RuntimeConstants {

    /** Host-side tool/image download cache; see {@link dev.incusspawn.tool.DownloadCache}. */
    public static final Path DOWNLOAD_CACHE_DIR = Environment.downloadCacheDir();

    /** Host-side Claude skill cache; see {@link dev.incusspawn.tool.SkillsCache}. */
    public static final Path SKILLS_CACHE_DIR = Environment.skillsCacheDir();

    /**
     * Alias for {@link ToolDefLoader#CDI_TOOLS}, kept for callers that reference it here.
     * Production metadata lookups read {@link ToolDefLoader#CDI_TOOLS} directly so they do not
     * trigger host-path resolution in this class.
     */
    public static final List<ToolSetup> CDI_TOOLS = ToolDefLoader.CDI_TOOLS;

    private RuntimeConstants() {}
}
