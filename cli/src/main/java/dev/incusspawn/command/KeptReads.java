package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.util.HostFile;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;

/**
 * The last reading of each instance's guest ({@link GuestRead}), kept on the host so a stopped
 * instance shows what it held without being started (#2752). Every read of a running guest the
 * overview makes that ends well is kept, and so is one made just before each stop isx makes ({@link #beforeStop}),
 * since a stopped instance's clones and sessions cannot change until it starts again.
 *
 * <p>One file per instance incarnation, so a new instance of the same name never shows an older
 * one's reading. What is kept is the guest's answer as the exec gave it, already bounded, and it is
 * parsed again by {@link GuestRead#parse} when shown, so it stays the guest's untrusted text; an
 * answer to another version of the script is not read back. Each file is written whole or not at
 * all, readable by the host user alone.
 */
public record KeptReads(Path dir) {

    /**
     * How long the read before a stop may take: a person waits for the stop, and the read
     * usually takes well under a second (docs/dev/PERFORMANCE-NOTES.md "The overview's guest read, on Linux").
     */
    static final Duration STOP_LIMIT = Duration.ofSeconds(2);

    /** A temporary file older than this is a write that never finished. */
    private static final Duration STALE_TEMP = Duration.ofHours(1);

    /** Names the script a kept answer came from, so a changed script never parses an older one's answer. */
    static final String SCRIPT_SHA = ToolDef.sha256hex(GuestRead.SCRIPT);

    /** A file larger than any answer the bound lets through, with its JSON escapes, is not read. */
    private static final long MAX_FILE = 8L * (GuestRead.MAX_OUTPUT + 1024);

    public static KeptReads host() {
        return new KeptReads(Environment.cacheDir().resolve("overview-reads"));
    }

    static String key(String name, String incarnation) {
        return ToolDef.sha256hex(name + "\n" + incarnation);
    }

    /** The kept reading of the instance, with its time; null when there is none or it cannot be read. */
    public GuestRead get(String name, String incarnation) {
        var answer = answer(name, incarnation);
        return answer == null ? null : answer.parsed();
    }

    /** The kept answer as the guest gave it; null when there is none or it cannot be read. */
    private GuestRead.Answer answer(String name, String incarnation) {
        if (incarnation.isEmpty()) return null;
        var file = dir.resolve(key(name, incarnation) + ".json");
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_FILE) return null;
            var json = JqValues.parseStrict(Files.readString(file));
            if (!name.equals(json.pathText("name", null)) || !incarnation.equals(json.pathText("incarnation", null))
                    || !SCRIPT_SHA.equals(json.pathText("script", null))) return null;
            var output = json.pathText("output", null);
            if (output == null || output.length() > GuestRead.MAX_OUTPUT) return null;
            var cut = json.getField("cut");
            var atStop = json.getField("at_stop");
            return new GuestRead.Answer((int) Jjq.longOr(json.getField("exit"), -1), output,
                    cut == null || !cut.isBoolean() || cut.booleanValue(), Instant.parse(json.pathText("at", "")),
                    atStop != null && atStop.isBoolean() && atStop.booleanValue(), json.pathText("last_used_at", null));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Keeps {@code answer} as the instance's last reading, only when the script ended well (exit 0):
     * a read killed at its limit, cut short by a stop or failed would replace a good earlier
     * reading with unknown. One that cannot be written is only not kept.
     */
    void put(String name, String incarnation, GuestRead.Answer answer) {
        if (incarnation.isEmpty() || answer.exit() != 0) return;
        var builder = JqObject.builder(9)
                .put("name", name)
                .put("incarnation", incarnation)
                .put("script", SCRIPT_SHA)
                .put("at", answer.at().toString())
                .put("at_stop", answer.atStop());
        if (answer.lastUsed() != null) builder.put("last_used_at", answer.lastUsed());
        var json = builder
                .put("exit", (long) answer.exit())
                .put("cut", answer.cut())
                .put("output", answer.output())
                .build().toJsonString();
        try {
            OwnDirectory.createPrivate(dir);
            HostFile.at(dir.resolve(key(name, incarnation) + ".json"))
                    .remadeWhenLost().notFollowingLinks().ownerOnly().replace(json);
        } catch (IOException | RuntimeException e) {
            // The overview still shows the read it made; only a later stopped view lacks it
        }
    }

    /**
     * Reads the running instance's guest and keeps the reading, just before isx stops it. Never
     * throws: a guest that does not answer in {@link #STOP_LIMIT}, or whose read fails, is stopped
     * all the same, and its earlier reading, if any, stays.
     */
    public void beforeStop(IncusClient incus, String name, String incarnation, String lastUsed) {
        if (incarnation == null || incarnation.isBlank()) return;
        try {
            put(name, incarnation.strip(), GuestRead.ask(incus, name, STOP_LIMIT).of(true, blankToNull(lastUsed)));
        } catch (RuntimeException e) {
            // Not kept: the stop is what was asked for
        }
    }

    /**
     * Before a stop that does not read the guest: a reading kept for an earlier stop, one that
     * failed, is no longer the one just before the stop, since the guest ran on after it. Asks
     * nothing of the guest and never throws.
     */
    void beforeUnreadStop(String name, String incarnation) {
        var answer = answer(name, incarnation);
        if (answer != null && answer.atStop()) put(name, incarnation, answer.of(false, answer.lastUsed()));
    }

    /**
     * Moves the instance's reading to its new name, after a rename: it is the same instance, with
     * the same incarnation. Never throws; a reading that cannot be moved is only lost.
     */
    public void renamed(String from, String to, String incarnation) {
        var answer = answer(from, incarnation);
        if (answer == null) return;
        put(to, incarnation, answer);
        try {
            HostFile.delete(dir.resolve(key(from, incarnation) + ".json")).under(dir).ifPresent();
        } catch (IOException | RuntimeException e) {
            // Shown for no instance once the old name is gone: the next full overview removes it
        }
    }

    /** Removes the readings of instances not in {@code instances}: they were destroyed. */
    public void prune(List<InstanceInfo> instances) {
        if (!Files.isDirectory(dir)) return;
        var keep = new HashSet<String>();
        for (var i : instances) keep.add(key(i.name(), OverviewCommand.incarnation(i)) + ".json");
        try (var files = Files.list(dir)) {
            for (var file : files.toList()) {
                var fileName = file.getFileName().toString();
                if (fileName.endsWith(".json") && !keep.contains(fileName)) HostFile.delete(file).under(dir).ifPresent();
                // A write a crash interrupted left the guest's answer behind; one under way is younger
                else if (staleTemporary(file)) HostFile.delete(file).under(dir).ifPresent();
            }
        } catch (IOException | RuntimeException e) {
            // A reading left behind is shown for no instance: only its file stays
        }
    }

    /**
     * Whether {@code file} is a temporary copy a write left, {@code HostFile}'s or an older isx's
     * {@code .read*.tmp}, older than {@link #STALE_TEMP}; one a write is still filling is younger.
     */
    static boolean staleTemporary(Path file) {
        var name = file.getFileName().toString();
        if (!name.startsWith(".") || !name.endsWith(".tmp")) return false;
        try {
            // A directory or a link of that name is no copy a write left, and is not followed
            var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attributes.isRegularFile()
                    && attributes.lastModifiedTime().toInstant().isBefore(Instant.now().minus(STALE_TEMP));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Whether {@code read}, kept, is older than the instance's last start: it ran again after it.
     * Compared on {@code last_used_at} as Incus gave it, so the host's clock plays no part; a
     * reading an older isx kept, with none recorded, compares the read's time.
     */
    public static boolean beforeLastStart(GuestRead read, InstanceInfo instance) {
        if (read.at() == null) return false;
        if (read.lastUsed() != null) return !read.lastUsed().equals(lastUsed(instance));
        var started = OverviewCommand.lastUsed(instance);
        return started != null && read.at().isBefore(started);
    }

    /**
     * Whether a stopped instance's kept {@code read} may miss work: it started again after it, or
     * a live read made it, after which the guest may have worked until a stop isx did not make
     * (a host reboot, a shutdown in the guest). Only the read before a stop is exact.
     */
    public static boolean mayHaveChanged(GuestRead read, InstanceInfo instance) {
        return read.at() != null && (!read.atStop() || beforeLastStart(read, instance));
    }

    /** The instance's {@code last_used_at} as Incus gave it, null when the listing has none. */
    public static String lastUsed(InstanceInfo instance) {
        return instance.metadata() == null ? null : blankToNull(instance.metadata().pathText("last_used_at", ""));
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text.strip();
    }
}
