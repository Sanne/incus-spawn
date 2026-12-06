package dev.incusspawn;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tui.BackgroundTaskManager;
import dev.incusspawn.tui.FlockInstanceLockManager;
import dev.incusspawn.tui.InstanceLockManager;

import java.util.List;

/**
 * Singleton service registry. Services are initialized lazily at runtime on first access so a
 * short-lived command ({@code isx list}, {@code isx exec}, tab completion) never initializes
 * TUI-only services ({@link BackgroundTaskManager}, {@link FlockInstanceLockManager}) or
 * {@link ToolDefLoader}.
 *
 * <p>This class MUST remain listed in the native-image {@code --initialize-at-run-time} flag
 * (see {@code cli/src/main/resources-filtered/application.properties}), and lazy fields stay
 * directly on this class rather than in nested holder classes so GraalVM never captures host
 * sockets, file handles, or paths into the image heap.
 */
public final class RuntimeServices {

    private static volatile IncusClient incus;
    private static volatile BackgroundTaskManager bgTasks;
    private static volatile FlockInstanceLockManager lockMgr;
    private static volatile ToolDefLoader toolDefLoader;

    private RuntimeServices() {}

    public static IncusClient incus() {
        var c = incus;
        if (c == null) {
            synchronized (RuntimeServices.class) {
                c = incus;
                if (c == null) incus = c = new IncusClient();
            }
        }
        return c;
    }

    public static BackgroundTaskManager backgroundTasks() {
        var t = bgTasks;
        if (t == null) {
            synchronized (RuntimeServices.class) {
                t = bgTasks;
                if (t == null) bgTasks = t = new BackgroundTaskManager();
            }
        }
        return t;
    }

    public static InstanceLockManager lockManager() {
        var m = lockMgr;
        if (m == null) {
            synchronized (RuntimeServices.class) {
                m = lockMgr;
                if (m == null) lockMgr = m = new FlockInstanceLockManager();
            }
        }
        return m;
    }

    public static ToolDefLoader toolDefLoader() {
        var l = toolDefLoader;
        if (l == null) {
            synchronized (RuntimeServices.class) {
                l = toolDefLoader;
                if (l == null) toolDefLoader = l = new ToolDefLoader();
            }
        }
        return l;
    }

    public static List<ToolSetup> toolSetups() { return ToolDefLoader.CDI_TOOLS; }
}
