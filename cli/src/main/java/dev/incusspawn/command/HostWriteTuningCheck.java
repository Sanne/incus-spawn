package dev.incusspawn.command;

import dev.incusspawn.util.Privilege;
import dev.incusspawn.util.RootFile;
import dev.incusspawn.util.SudoPrompt;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code isx doctor}'s check of a Linux host's write tuning (#3370): the sysctl half of
 * docs/dev/MIGRATIONS.md "Host write tuning", offered behind a person's yes (design/doctor.md
 * "The host's write tuning is offered, never applied unasked").
 *
 * <p>Doctor speaks only on a host whose two values are the kernel's defaults, or where isx's file
 * is in place and a live value differs from it. A host someone else tuned gets no finding.
 */
final class HostWriteTuningCheck {

    private HostWriteTuningCheck() {}

    /** isx's own file, so deleting it undoes exactly this. */
    static final String CONF = "/etc/sysctl.d/91-isx-writeback.conf";

    static final String EXPIRE = "vm.dirty_expire_centisecs";
    static final String WRITEBACK = "vm.dirty_writeback_centisecs";

    /** The live values, which any user may read. */
    static final Path EXPIRE_LIVE = Path.of("/proc/sys/vm/dirty_expire_centisecs");
    static final Path WRITEBACK_LIVE = Path.of("/proc/sys/vm/dirty_writeback_centisecs");

    /** The kernel's defaults: 30 seconds before a change is old enough to write, and a flusher every 5. */
    static final Map<String, String> KERNEL_DEFAULTS = Map.of(EXPIRE, "3000", WRITEBACK, "500");

    /** The file's content, the same as the by-hand commands of the migration page write. */
    static final String CONTENT = """
            # isx: let short-lived build and agent scratch die in the page cache
            vm.dirty_expire_centisecs = 60000
            vm.dirty_writeback_centisecs = 3000
            """;

    static final String LABEL = "Host write tuning";

    /**
     * What the host holds: each live value ({@code null} when unreadable), and the content of
     * {@link #CONF} ({@code null} when it is not there).
     */
    record Host(Map<String, String> live, String conf) {}

    /** The host as this process reads it. */
    static Host read() {
        var live = new LinkedHashMap<String, String>();
        live.put(EXPIRE, strip(HostSetup.readIfReadable(EXPIRE_LIVE)));
        live.put(WRITEBACK, strip(HostSetup.readIfReadable(WRITEBACK_LIVE)));
        return new Host(live, HostSetup.readIfReadable(Path.of(CONF)));
    }

    /**
     * The finding for {@code host}, or null when there is nothing to say.
     *
     * @param offer   false once a person declined ({@code host-write-tuning.offer} in config.yaml)
     * @param apply   writes and applies {@link #CONTENT}
     * @param decline keeps a person's no
     */
    static DoctorCommand.Finding finding(Host host, boolean offer, DoctorCommand.Action apply,
                                         DoctorCommand.Action decline) {
        if (host.live().values().stream().anyMatch(v -> v == null)) return null;
        if (host.conf() != null) {
            var differing = new ArrayList<String>();
            var set = values(host.conf());
            for (var key : List.of(EXPIRE, WRITEBACK)) {
                var wanted = set.get(key);
                var now = host.live().get(key);
                if (wanted != null && !wanted.equals(now)) {
                    differing.add(key + " is " + now + " where " + CONF + " sets " + wanted);
                }
            }
            if (differing.isEmpty()) return null;
            // Both still the kernel's: the file was written but never applied, such as when
            // 'sysctl -p' failed after a yes, so no other program is to blame
            if (KERNEL_DEFAULTS.equals(host.live())) {
                return DoctorCommand.Finding.note(LABEL, "(" + CONF + " is in place but not applied: it applies"
                        + " at the next boot, or now with 'sudo sysctl -p " + CONF + "')");
            }
            return DoctorCommand.Finding.note(LABEL, "(" + String.join(", and ", differing)
                    + ": another program on this host sets it, such as a power manager like TLP."
                    + " isx does not offer the tuning again)");
        }
        if (!offer || !KERNEL_DEFAULTS.equals(host.live())) return null;
        return new DoctorCommand.Finding(DoctorCommand.Status.NOTE, LABEL,
                "(this host writes a change to disk once it is 30 seconds old, so most short-lived files"
                        + " of builds and agents are written and then deleted; holding changes for up to"
                        + " 10 minutes writes less)",
                new DoctorCommand.Remediation("Write " + CONF + " so this host holds changes for up to 10 minutes"
                        + " (sudo required)", false, apply, TRADE_OFF, decline));
    }

    /** What the offer says before its question: what the person gives up, and how to undo it. */
    static final List<String> TRADE_OFF = List.of(
            "This applies to every program on this host, not only to instances.",
            "A crash or a dead battery can then lose up to 10 minutes of changes a program did not"
                    + " flush, where it loses up to 30 seconds now. Changes a program flushed are safe either way.",
            "Deleting " + CONF + " and restarting this host undoes it.");

    /** What a no says: the offer is not made again, and how to get it back. */
    static final String DECLINED = "isx doctor does not offer it again. Delete 'host-write-tuning' from"
            + " config.yaml to be offered it again";

    /** Writes {@link #CONF} as root and applies it, through the same steps as isx init's sysctls. */
    static void apply() throws IOException {
        try (var staged = RootFile.stage(CONTENT)) {
            if (run(staged.replace(CONF, "0644")) != 0) throw new IOException("isx could not write " + CONF);
        }
        if (run("sudo", "sysctl", "-p", CONF) != 0) {
            throw new IOException("isx wrote " + CONF + " but could not apply it now; it applies at the next boot");
        }
    }

    private static int run(String... command) throws IOException {
        Privilege.check(command);
        try {
            return SudoPrompt.run(SudoPrompt.SHORT, command).exit();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running: " + RootFile.shown(command), e);
        }
    }

    /**
     * The values a sysctl.d file sets, by dotted key: {@code key = value} lines, a key written with
     * slashes or a leading {@code -} included, and comments skipped.
     */
    static Map<String, String> values(String conf) {
        var values = new LinkedHashMap<String, String>();
        for (var line : conf.lines().toList()) {
            var text = line.strip();
            if (text.isEmpty() || text.startsWith("#") || text.startsWith(";")) continue;
            int eq = text.indexOf('=');
            if (eq < 0) continue;
            var key = text.substring(0, eq).strip();
            if (key.startsWith("-")) key = key.substring(1);
            values.put(key.replace('/', '.'), text.substring(eq + 1).strip());
        }
        return values;
    }

    private static String strip(String value) {
        return value == null ? null : value.strip();
    }
}
