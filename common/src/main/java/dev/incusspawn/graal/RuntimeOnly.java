package dev.incusspawn.graal;

/**
 * Build-time call-site guard that fails {@code native-image} immediately if a static initializer
 * attempts to read host-specific runtime state (home directory, environment variables, CPU count,
 * host RAM, or {@code config.yaml}).
 *
 * <p>Unlike {@link BakedHostStateFeature}, which inspects objects that reach the image heap, this
 * guard catches non-string host state such as integer CPU counts or memory sizes, works even when
 * building inside {@code /home/agentuser}, and fails at the exact offending {@code <clinit>} call
 * site with a full stack trace.
 *
 * <p>At image-build time GraalVM sets {@code org.graalvm.nativeimage.imagecode=buildtime}; at image
 * run time the property is {@code runtime} (and unset on a plain JVM), so this check adds zero
 * external dependencies and never fires outside image-build time. In the image itself the method
 * is substituted by an empty one ({@code NativeImageSubstitutions}), so it costs nothing there.
 */
public final class RuntimeOnly {
    static final String IMAGE_CODE_PROPERTY = "org.graalvm.nativeimage.imagecode";
    static final String BUILDTIME = "buildtime";

    private RuntimeOnly() {}

    public static void requireRuntime(String what) {
        if (BUILDTIME.equals(System.getProperty(IMAGE_CODE_PROPERTY))) {
            throw new AssertionError("Build-time initialization attempted to read runtime host state ("
                    + what + "). Resolve host state at run time, or defer the calling class via"
                    + " --initialize-at-run-time (see .claude/rules/native-image.md).");
        }
    }
}
