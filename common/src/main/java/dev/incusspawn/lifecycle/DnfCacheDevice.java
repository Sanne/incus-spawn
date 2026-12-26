package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.TerminalText;

import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.ArrayList;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The disk device that mounts the shared DNF cache volume into a build (#2817). The cache only
 * saves downloads, so an instance starts without it when Incus cannot mount it, rather than not
 * at all.
 */
public final class DnfCacheDevice {

    private DnfCacheDevice() {}

    /** The device's name on a build instance, which is also the custom volume's name. */
    public static final String NAME = "dnf-cache";

    /**
     * What the volume is created with, and set to on one an older isx created: an idmapped mount,
     * so every container sees the files as its own ID mapping needs. Without it Incus rewrites the
     * files' ownership for one container's mapping and refuses to start another container whose
     * mapping differs while the first still holds the volume, a stopped failed build included.
     */
    public static final Map<String, String> VOLUME_CONFIG = Map.of("security.shifted", "true");

    /** How wide the warning's detail lines are: the build's frame (#2588). */
    private static final int DETAIL_WIDTH = 56;

    /**
     * Whether a copy of {@code template}, as Incus returns it, may mount the volume (#3744): what
     * an earlier build or update left in it runs as root from its boot, and could change what every
     * later build reads. Not for a template with an untrusted lineage or a project's definition in
     * its build, nor one marked {@link Metadata#DNF_CACHE_WITHHELD}. Asked of the template, since
     * its copy is stamped untrusted while it is built or updated.
     */
    public static boolean allowedFor(JqValue template) {
        var config = template.path("config");
        return HostIntegration.trustedConfig(config)
                && !Metadata.TYPE_PROJECT.equals(config.pathText(Metadata.TYPE, ""))
                && config.pathText(Metadata.DNF_CACHE_WITHHELD, "").isEmpty();
    }

    /**
     * Whether a start failed on this device: Incus names the device in quotes when it cannot
     * start it ({@code Failed to start device "dnf-cache"}) or set up its mount ({@code Failed to
     * setup device mount "dnf-cache"}), which no other device's failure does.
     */
    static boolean failedStart(Throwable e) {
        for (var cause = e; cause != null; cause = cause.getCause()) {
            var message = cause.getMessage();
            if (message != null && (message.contains("device \"" + NAME + "\"")
                    || message.contains("device mount \"" + NAME + "\""))) {
                return true;
            }
        }
        return false;
    }

    /**
     * After a start that failed on this device, remove it from {@code name} and say so. Returns
     * whether it was removed, so the caller starts once more; a removal that fails leaves the start's
     * own failure to stand.
     */
    static boolean dropAfterFailedStart(IncusClient incus, String name, Throwable failure, Output out) {
        try {
            incus.deviceRemove(name, NAME);
        } catch (RuntimeException e) {
            return false;
        }
        warnUnavailable(out, failure.getMessage());
        return true;
    }

    /**
     * Incus's refusal to share the volume between two ID mappings:
     * {@code Idmaps of container "x" and storage volume "dnf-cache" are not identical}.
     */
    private static final Pattern IDMAP_CLASH = Pattern.compile(
            "Idmaps of container \"([^\"]+)\" and storage volume \"" + NAME + "\" are not identical");

    /**
     * Say that a build goes on without the cache, and why, wrapped to the frame. Incus's own words
     * follow a plain explanation when the reason is an ID mapping clash. Incus names any other
     * container on the volume whose mapping differs, a build of another template still running, a
     * template or an instance in use included, so the advice destroys it only if it is a failed
     * build the user no longer needs. The command is isx's, since the host may have no incus CLI,
     * and on a line of its own so that it copies whole.
     */
    public static void warnUnavailable(Output out, String reason) {
        if (reason == null) return;
        var clash = IDMAP_CLASH.matcher(reason);
        var lines = new ArrayList<String>();
        if (clash.find()) {
            var holder = OutputFormat.oneLine(clash.group(1));
            lines.addAll(OutputFormat.wrap("The instance " + holder + " also uses the cache, with a different ID"
                    + " mapping. If it is a failed build you no longer need, this frees the cache:", DETAIL_WIDTH));
            lines.add("isx destroy " + holder);
        }
        lines.addAll(OutputFormat.wrap(OutputFormat.oneLine(reason), DETAIL_WIDTH));
        out.warn(TerminalText.literal("Could not mount the DNF cache, so builds are slower."),
                lines.stream().map(TerminalText::line).toArray(TerminalText[]::new));
    }
}
