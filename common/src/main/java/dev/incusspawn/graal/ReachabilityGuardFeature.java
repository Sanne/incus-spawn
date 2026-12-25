package dev.incusspawn.graal;

import org.graalvm.nativeimage.hosted.Feature;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Conclusive build-time reachability guard for GraalVM native images.
 *
 * <p>Replaces the old {@code SyscallReachabilityFeature}, which checked abstract declarations on
 * {@code SystemPropertiesSupport} (always returning {@code false} on GraalVM 25) and tried to ban
 * lazy property resolvers that GraalVM stores in one shared {@code lazySystemProperties} map
 * whenever any code calls {@code System.getProperty}.
 *
 * <p>Instead, this guard enforces invariants that GraalVM's points-to analysis answers conclusively:
 * <ul>
 *   <li><b>Linux {@code os.name} resolver elimination:</b> looks up the concrete
 *       {@code SystemPropertiesSupport.singleton().getClass()} and asserts its non-abstract
 *       {@code osNameValue()} override is unreachable, proving {@code -Dsvm.targetName=Linux}
 *       eliminated {@code uname()} for {@code os.name}. (On macOS {@code osNameValue()} returns a
 *       constant with no syscall.)</li>
 *   <li><b>Platform dead-code pruning:</b> verifies that constant-folding {@code Platform.IS_MAC_OS}
 *       / {@code Platform.IS_LINUX} keeps OS-specific classes and methods out of the wrong OS's
 *       binary.</li>
 *   <li><b>Windows pruning:</b> verifies that tamboui's Windows terminal stays out of the CLI on
 *       every OS.</li>
 *   <li><b>Cross-module pruning:</b> verifies that the CLI stays free of Quarkus ArC (CDI) and
 *       that the proxy stays free of CLI/build-only classes from {@code common}.</li>
 * </ul>
 */
public class ReachabilityGuardFeature implements Feature {

    private static final String SYS_PROP_SUPPORT = "com.oracle.svm.core.jdk.SystemPropertiesSupport";

    /** macOS-only classes that constant-folding {@code Platform.IS_MAC_OS} must prune from Linux binaries. */
    static final List<String> LINUX_FORBIDDEN_CLASSES = List.of(
            "dev.incusspawn.vm.VmAgentClient",
            "dev.incusspawn.vm.VmControl",
            "dev.incusspawn.vm.VmNetwork",
            "dev.incusspawn.proxy.LaunchdJob");

    /**
     * macOS-only methods whose declaring class also carries cross-platform helpers (for example,
     * {@code VmManager.gatewayIp()} / {@code VmManager.humanSize(long)} or {@code MacKeychainTrust.Trust.NONE}).
     */
    static final List<MethodTarget> LINUX_FORBIDDEN_METHODS = List.of(
            new MethodTarget("dev.incusspawn.vm.VmManager", "start"),
            new MethodTarget("dev.incusspawn.vm.VmManager", "stop"),
            new MethodTarget("dev.incusspawn.vm.VmManager", "ensureRunning"),
            new MethodTarget("dev.incusspawn.vm.VmManager", "restart"),
            new MethodTarget("dev.incusspawn.vm.VmDisk", "read"),
            new MethodTarget("dev.incusspawn.util.MacKeychainTrust", "read"));

    /** Linux-only classes that constant-folding {@code Platform.IS_LINUX} must prune from macOS binaries. */
    static final List<String> MACOS_FORBIDDEN_CLASSES = List.of(
            "dev.incusspawn.incus.BtrfsSysfs");

    /**
     * Classes that must stay out of the CLI binary on every OS. {@code Arc} is ArC's public entry,
     * through which Quarkus starts the CDI container, and {@code ArcContainerImpl} is that container,
     * reachable only when one is started. The CLI does not depend on ArC, so the build reports both
     * as not on the class path until a dependency brings ArC in, and then checks them.
     */
    static final List<String> CLI_FORBIDDEN_CLASSES = List.of(
            "io.quarkus.arc.Arc",
            "io.quarkus.arc.impl.ArcContainerImpl");

    /** CLI/build-only classes in {@code common} that must stay out of the proxy binary on every OS. */
    static final List<String> PROXY_FORBIDDEN_CLASSES = List.of(
            "dev.incusspawn.incus.InteractiveShell",
            "dev.incusspawn.incus.ShellStatusBar",
            "dev.incusspawn.incus.Terminfo",
            "dev.incusspawn.incus.TmuxSplit",
            "dev.incusspawn.lifecycle.BranchFlow",
            "dev.incusspawn.lifecycle.InstanceLifecycle",
            "dev.incusspawn.tool.BackgroundDownloads",
            "dev.incusspawn.tool.SkillsCache");

    /**
     * CLI/build-only methods in {@code common} whose declaring class has a tiny shared helper used
     * by the proxy: {@code Upstream} parses {@code Retry-After} via {@code DownloadCache.retryAfter}, and
     * loading a tool definition checks its skill pin with {@code PinnedSkills.repoProblem} and its siblings.
     */
    static final List<MethodTarget> PROXY_FORBIDDEN_METHODS = List.of(
            new MethodTarget("dev.incusspawn.tool.DownloadCache", "download"),
            new MethodTarget("dev.incusspawn.tool.PinnedSkills", "fetch"));

    /** Additional classes that must stay out of the Linux proxy binary once macOS VM code is pruned. */
    static final List<String> PROXY_LINUX_FORBIDDEN_CLASSES = List.of(
            "dev.incusspawn.vm.VmManager",
            "java.net.http.HttpClient");

    /** Linux-only classes in {@code cli} that constant-folding {@code Platform.IS_LINUX} / {@code Platform.IS_MAC_OS} must prune from macOS CLI binaries. */
    static final List<String> CLI_MACOS_FORBIDDEN_CLASSES = List.of(
            "dev.incusspawn.command.HostSetup",
            "dev.incusspawn.command.HostWriteTuningCheck",
            "dev.incusspawn.command.UfwScript");

    /**
     * Windows-only library classes that must stay out of the CLI binary on every OS. tamboui's
     * {@code PanamaBackend.createPlatformTerminal()} constructs {@code WindowsTerminal} when
     * {@code PlatformConstants.isWindows()}; the CLI initializes {@code PlatformConstants} at build
     * time, so that branch folds to false and the class is pruned. Deferred, {@code PlatformConstants}
     * would leave the branch to run time, and the Windows console code would reach the binary with
     * no error: this check is what fails then.
     */
    static final List<String> CLI_WINDOWS_ONLY_CLASSES = List.of(
            "dev.tamboui.backend.panama.windows.WindowsTerminal");

    record MethodTarget(String className, String methodName) {}

    @Override
    public String getDescription() {
        return "Verifies OS-specific dead-code pruning, cross-module pruning, and Linux os.name elimination";
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        boolean linux = org.graalvm.nativeimage.Platform.includedIn(org.graalvm.nativeimage.Platform.LINUX.class);
        boolean macOs = org.graalvm.nativeimage.Platform.includedIn(org.graalvm.nativeimage.Platform.DARWIN.class);
        boolean isCli = access.findClassByName("dev.incusspawn.IncusSpawn") != null;
        boolean isProxy = access.findClassByName("dev.incusspawn.proxy.ProxyMain") != null;

        System.err.println();
        System.err.printf("[isx-reachability-guard] Checking dead-code pruning (target=%s, module=%s):%n",
                linux ? "linux" : macOs ? "macos" : "other",
                isCli ? "cli" : isProxy ? "proxy" : "unknown");

        if (!isCli && !isProxy) {
            throw new Error("[isx-reachability-guard] Build aborted: neither dev.incusspawn.IncusSpawn nor"
                    + " dev.incusspawn.proxy.ProxyMain is in the image, so no module's checks would run."
                    + " Update " + ReachabilityGuardFeature.class.getSimpleName() + " if an entry point moved.");
        }

        List<String> violations = new ArrayList<>();

        if (linux) {
            checkLinuxOsNameEliminated(access, violations);
            for (var name : LINUX_FORBIDDEN_CLASSES) checkClassUnreachable(access, name, "macOS-only", violations);
            for (var target : LINUX_FORBIDDEN_METHODS) checkMethodUnreachable(access, target, "macOS-only", violations);
        }
        if (macOs) {
            for (var name : MACOS_FORBIDDEN_CLASSES) checkClassUnreachable(access, name, "Linux-only", violations);
        }
        if (isCli) checkCliClasses(access, violations);
        if (isCli && macOs) {
            for (var name : CLI_MACOS_FORBIDDEN_CLASSES) checkClassUnreachable(access, name, "Linux-only", violations);
        }
        if (isProxy) {
            for (var name : PROXY_FORBIDDEN_CLASSES) checkClassUnreachable(access, name, "CLI/build-only", violations);
            for (var target : PROXY_FORBIDDEN_METHODS) checkMethodUnreachable(access, target, "CLI/build-only", violations);
            if (linux) {
                for (var name : PROXY_LINUX_FORBIDDEN_CLASSES) {
                    checkClassUnreachable(access, name, "unused in Linux proxy", violations);
                }
            }
        }
        System.err.println();

        if (!violations.isEmpty()) {
            throw new Error("[isx-reachability-guard] Build aborted: " + violations.size()
                    + " pruning check(s) failed in the native image:\n  "
                    + String.join("\n  ", violations)
                    + "\nCheck Platform.isMacOS()/isLinux() guards, module dependencies, and -Dsvm.targetName=Linux.");
        }
    }

    static void checkCliClasses(AfterAnalysisAccess access, List<String> violations) {
        for (var name : CLI_FORBIDDEN_CLASSES) checkClassUnreachable(access, name, "CLI stays CDI-free", false, violations);
        // tamboui's panama jar is on the CLI classpath: a missing class means it moved or was renamed.
        for (var name : CLI_WINDOWS_ONLY_CLASSES) checkClassUnreachable(access, name, "Windows-only", true, violations);
    }

    private void checkLinuxOsNameEliminated(AfterAnalysisAccess access, List<String> violations) {
        try {
            Class<?> supportBase = Class.forName(SYS_PROP_SUPPORT);
            Object singleton = supportBase.getMethod("singleton").invoke(null);
            if (singleton == null) {
                violations.add(SYS_PROP_SUPPORT + ".singleton() returned null — cannot verify os.name elimination");
                return;
            }
            Method concrete = findConcreteDeclaredMethod(singleton.getClass(), "osNameValue");
            if (concrete == null) {
                violations.add("Concrete osNameValue() not found on " + singleton.getClass().getName()
                        + " — update " + ReachabilityGuardFeature.class.getSimpleName());
                return;
            }
            if (access.isReachable(concrete)) {
                System.err.printf("[isx-reachability-guard]   !!  %s.osNameValue() — REACHABLE (uname() not eliminated)%n",
                        concrete.getDeclaringClass().getSimpleName());
                violations.add(concrete.getDeclaringClass().getName()
                        + ".osNameValue() is reachable (missing -Dsvm.targetName=Linux?)");
            } else {
                System.err.printf("[isx-reachability-guard]   ok  %s.osNameValue() — unreachable (os.name baked)%n",
                        concrete.getDeclaringClass().getSimpleName());
            }
        } catch (ReflectiveOperationException e) {
            violations.add("Could not inspect " + SYS_PROP_SUPPORT + ".osNameValue(): " + e);
        }
    }

    static Method findConcreteDeclaredMethod(Class<?> type, String methodName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method m = current.getDeclaredMethod(methodName);
                if (!Modifier.isAbstract(m.getModifiers())) return m;
            } catch (NoSuchMethodException ignored) {}
        }
        return null;
    }

    /** Finds every concrete (non-abstract) declared method with {@code methodName} on {@code type} or its superclasses. */
    static List<Method> findConcreteDeclaredMethods(Class<?> type, String methodName) {
        List<Method> found = new ArrayList<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method m : current.getDeclaredMethods()) {
                if (m.getName().equals(methodName) && !Modifier.isAbstract(m.getModifiers())) {
                    found.add(m);
                }
            }
        }
        return found;
    }

    private static void checkClassUnreachable(AfterAnalysisAccess access, String className,
                                              String why, List<String> violations) {
        checkClassUnreachable(access, className, why, isOwn(className), violations);
    }

    private static void checkClassUnreachable(AfterAnalysisAccess access, String className,
                                              String why, boolean mustExistOnClassPath, List<String> violations) {
        Class<?> clazz = access.findClassByName(className);
        if (clazz == null && mustExistOnClassPath) {
            notFound(className, why, violations);
            return;
        }
        if (clazz == null) {
            notOnClassPath(className, why);
            return;
        }
        if (access.isReachable(clazz)) {
            List<String> reachableMethods = new ArrayList<>();
            for (Method m : clazz.getDeclaredMethods()) {
                if (access.isReachable(m)) {
                    reachableMethods.add(m.getName());
                    if (reachableMethods.size() >= 5) break;
                }
            }
            String detail = reachableMethods.isEmpty() ? "" : " [reachable methods: " + String.join(", ", reachableMethods) + "]";
            System.err.printf("[isx-reachability-guard]   !!  %s — REACHABLE (%s)%s%n", className, why, detail);
            violations.add(className + " is reachable (" + why + ")" + detail);
        } else {
            System.err.printf("[isx-reachability-guard]   ok  %s — unreachable (%s)%n", className, why);
        }
    }

    private static void checkMethodUnreachable(AfterAnalysisAccess access, MethodTarget target,
                                               String why, List<String> violations) {
        Class<?> clazz = access.findClassByName(target.className());
        if (clazz == null && isOwn(target.className())) {
            notFound(target.className(), why, violations);
            return;
        }
        if (clazz == null) {
            notOnClassPath(target.className() + "." + target.methodName() + "(..)", why);
            return;
        }
        List<Method> methods = findConcreteDeclaredMethods(clazz, target.methodName());
        if (methods.isEmpty()) {
            violations.add(target.className() + "." + target.methodName()
                    + "(..) not found — update " + ReachabilityGuardFeature.class.getSimpleName());
            return;
        }
        List<Method> reachable = methods.stream().filter(access::isReachable).toList();
        if (!reachable.isEmpty()) {
            System.err.printf("[isx-reachability-guard]   !!  %s.%s(..) — REACHABLE (%d/%d overloads, %s)%n",
                    target.className(), target.methodName(), reachable.size(), methods.size(), why);
            violations.add(target.className() + "." + target.methodName() + "(..) is reachable (" + why + ")");
        } else {
            System.err.printf("[isx-reachability-guard]   ok  %s.%s(..) — unreachable (%s)%n",
                    target.className(), target.methodName(), why);
        }
    }

    /**
     * isx's own classes are always on the image's class path, so one the build cannot find was
     * renamed or moved, and its check would otherwise pass without a word.
     */
    static boolean isOwn(String className) {
        return className.startsWith("dev.incusspawn.");
    }

    /**
     * A JDK or library class that the image's class path does not hold cannot be reached. The line
     * says "not on the class path" rather than "unreachable", so a check that tests nothing shows.
     */
    private static void notOnClassPath(String what, String why) {
        System.err.printf("[isx-reachability-guard]   ok  %s — not on the class path (%s)%n", what, why);
    }

    private static void notFound(String className, String why, List<String> violations) {
        System.err.printf("[isx-reachability-guard]   !!  %s — NOT FOUND (%s)%n", className, why);
        violations.add(className + " not found (" + why + ") — update "
                + ReachabilityGuardFeature.class.getSimpleName());
    }
}
