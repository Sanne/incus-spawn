package dev.incusspawn.tool;

import java.nio.file.Path;
import java.util.List;

/** Test access to a loader that reads a given directory as a project's {@code .incus-spawn/tools/}. */
public final class ProjectToolLoaders {

    private ProjectToolLoaders() {}

    /** A loader over {@code searchPaths} that reads {@code projectToolsDir} as the project's tools. */
    public static ToolDefLoader withProjectTools(List<String> searchPaths, Path projectToolsDir) {
        var loader = new ToolDefLoader(searchPaths);
        loader.setProjectToolsDir(projectToolsDir);
        return loader;
    }
}
