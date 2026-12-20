package dev.incusspawn.tailscale;

import dev.incusspawn.config.RexConfig;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.util.HostFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.regex.Pattern;

/**
 * What the proxy's Rex bridge serves on this host, as it last wrote it (#3394): the host's
 * Tailscale name, the bridge's subnet and the port range. An instance's URL follows from these and
 * its static address ({@link #url}), so isx prints it, lists it and gives it to Rex without asking
 * Tailscale or Incus anything (design/proxy.md "The Rex bridge over Tailscale").
 *
 * <p>The proxy writes it while the host's Tailscale can carry the bridge, and deletes it when it
 * cannot, when {@code rex.tailscale} is {@code false} and when the proxy stops. Absent, no instance
 * is served.
 *
 * @param host   the host's MagicDNS name, such as {@code host.tailnet.ts.net}
 * @param subnet the bridge's subnet, whose addresses give the ports
 * @param ports  {@code rex.tailscale-port-range}, else {@link RexConfig#DEFAULT_PORT_RANGE}
 */
public record RexBridgeState(String host, CidrUtils.Cidr subnet, RexConfig.PortRange ports) {

    /** A DNS name as Tailscale gives it: nothing a terminal or a command line could misread. */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");

    public RexBridgeState {
        if (!HOST.matcher(host).matches()) throw new IllegalArgumentException("not a host name: " + host);
    }

    /**
     * The port of the instance at {@code address}: the range's first port plus the address's
     * position in the subnet. Empty for an address outside the subnet, or one whose port would be
     * past the range's last.
     */
    public OptionalInt port(String address) {
        return port(ports, subnet, address);
    }

    /** {@link #port(String)} for a range and subnet the caller holds. */
    public static OptionalInt port(RexConfig.PortRange range, CidrUtils.Cidr subnet, String address) {
        long ip;
        try {
            ip = CidrUtils.ipToLong(address);
        } catch (IllegalArgumentException notIpv4) {
            return OptionalInt.empty();
        }
        if (!CidrUtils.isInSubnet(address, subnet)) return OptionalInt.empty();
        long port = range.first() + ip - subnet.network();
        return port > range.last() ? OptionalInt.empty() : OptionalInt.of((int) port);
    }

    /** The URL the bridge serves the instance at {@code address} on, or empty when it has no port. */
    public Optional<String> url(String address) {
        var port = port(address);
        return port.isEmpty() ? Optional.empty() : Optional.of("https://" + host + ":" + port.getAsInt());
    }

    /** This state on one line, so a record can say which state it saw. */
    public String key() {
        return text().strip().replace('\n', ' ');
    }

    /** The file's content: one {@code key value} line each. */
    String text() {
        return "host " + host + "\nsubnet " + CidrUtils.longToIp(subnet.network()) + "/" + subnet.prefixLen()
                + "\nports " + ports + "\n";
    }

    /** The state {@code text} holds, or empty when it is not one this class wrote. */
    static Optional<RexBridgeState> parse(String text) {
        String host = null;
        String subnet = null;
        String ports = null;
        for (var line : text.lines().toList()) {
            var space = line.indexOf(' ');
            if (space < 0) continue;
            var value = line.substring(space + 1).strip();
            switch (line.substring(0, space)) {
                case "host" -> host = value;
                case "subnet" -> subnet = value;
                case "ports" -> ports = value;
                default -> { }
            }
        }
        if (host == null || subnet == null || ports == null) return Optional.empty();
        try {
            return Optional.of(new RexBridgeState(host, CidrUtils.parseCidr(subnet), RexConfig.portRange(ports)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** What the proxy last wrote at {@code file}, or empty when it wrote nothing or isx cannot read it. */
    public static Optional<RexBridgeState> read(Path file) {
        try {
            return HostFile.readStringIfPresent(file).flatMap(RexBridgeState::parse);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** {@link #read(Path)} of {@link dev.incusspawn.Environment#rexBridgeStateFile}. */
    public static Optional<RexBridgeState> read() {
        return read(dev.incusspawn.Environment.rexBridgeStateFile());
    }

    /** Writes this at {@code file}, unless it already holds it, so an unchanged check writes nothing. */
    public void write(Path file) throws IOException {
        if (read(file).filter(this::equals).isPresent()) return;
        Files.createDirectories(file.getParent());
        // Read again by every start: a lost one is written again by the proxy's next check
        HostFile.at(file).remadeWhenLost().notFollowingLinks().ownerOnly().replace(text());
    }

    /** Deletes the file at {@code file}: the bridge serves nothing. */
    public static void clear(Path file) throws IOException {
        // Its directory is the state directory the caller keeps for isx (Environment.rexBridgeStateFile)
        HostFile.delete(file).under(file.getParent()).ifPresent();
    }
}
