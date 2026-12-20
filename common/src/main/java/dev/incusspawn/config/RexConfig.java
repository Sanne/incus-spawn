package dev.incusspawn.config;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * {@code rex:} in config.yaml: whether isx serves each instance's Rex at the host's Tailscale
 * address, for the person's other devices on the same tailnet (#3392).
 *
 * <pre>
 * rex:
 *   tailscale: auto          # auto (default), true or false
 *   tailscale-port-range: 41000-41999
 * </pre>
 *
 * <p>Kept as the raw YAML value on {@link SpawnConfig}, like {@link WorkshopConfig}: a mistyped
 * section must not fail the whole {@code config.yaml}. It fails closed: a section that is not a
 * mapping, an unknown key, a {@code tailscale:} value isx does not know or a port range it cannot
 * read turns the bridge off, with a warning, since a typo must not open a listener.
 *
 * @param tailscale whether the bridge runs
 * @param portRange the ports the bridge may listen on, or null for isx's own choice
 */
public record RexConfig(Tailscale tailscale, PortRange portRange) {

    /** The key in config.yaml. */
    public static final String KEY = "rex";

    /** Keys accepted under {@code rex:}; held equal to {@code site/schema/config.json} by {@code EditorSchemasTest}. */
    static final Set<String> KEYS = Set.of("tailscale", "tailscale-port-range");

    /** No section: {@code auto}, and isx's own ports. */
    public static final RexConfig DEFAULT = new RexConfig(Tailscale.AUTO, null);

    /**
     * isx's own ports, when {@code tailscale-port-range} names none: room for a bridge subnet up to
     * a {@code /22}, whose addresses are an instance's position in it (#3393).
     */
    public static final PortRange DEFAULT_PORT_RANGE = new PortRange(41000, 42023);

    /** The ports the bridge listens on: the configured range, else {@link #DEFAULT_PORT_RANGE}. */
    public PortRange ports() {
        return portRange == null ? DEFAULT_PORT_RANGE : portRange;
    }

    /** {@code rex.tailscale}. */
    public enum Tailscale {
        /**
         * On only where the person already set Tailscale up: running, owned by a user, readable by
         * isx. It never fails, warns or asks for privilege on a start.
         */
        AUTO,
        /** On, and a start says why when it cannot be. */
        ON,
        /** Off. */
        OFF
    }

    /** The ports the bridge may listen on, both ends included. */
    public record PortRange(int first, int last) {
        public PortRange {
            if (first < 1024 || last > 65535 || first > last) {
                throw new IllegalArgumentException("expected two ports from 1024 to 65535, the first not above the last");
            }
        }

        @Override
        public String toString() { return first + "-" + last; }

        /** How many ports the range holds. */
        public int size() { return last - first + 1; }

        /**
         * How many ports a range needs to give every instance address of {@code subnet} one: up to
         * the position of its last address before the broadcast.
         */
        public static long neededFor(dev.incusspawn.incus.CidrUtils.Cidr subnet) {
            return Math.max(1, (1L << (32 - subnet.prefixLen())) - 1);
        }
    }

    /** The section {@code raw} declares, each wrong value said through {@code warn}. */
    static RexConfig of(Object raw, Consumer<String> warn) {
        if (raw == null) return DEFAULT;
        if (!(raw instanceof Map<?, ?> map)) {
            warn.accept("Ignoring " + KEY + ": in config.yaml (expected tailscale: under it); the Tailscale bridge is off");
            return new RexConfig(Tailscale.OFF, null);
        }
        for (var key : map.keySet()) {
            if (!KEYS.contains(String.valueOf(key))) {
                // A misspelt "tailscale: false" must not leave the default, auto, on.
                warn.accept("Ignoring " + KEY + ": in config.yaml: "
                        + MappedDefinition.unknownKey(key, List.copyOf(KEYS), "") + "; the Tailscale bridge is off");
                return new RexConfig(Tailscale.OFF, null);
            }
        }
        var tailscale = tailscale(map.get("tailscale"), warn);
        PortRange range = null;
        var rawRange = map.get("tailscale-port-range");
        if (rawRange != null) {
            try {
                range = portRange(String.valueOf(rawRange));
            } catch (IllegalArgumentException e) {
                // A mistyped range must not leave the bridge on ports the person did not choose.
                warn.accept("Ignoring " + KEY + ".tailscale-port-range in config.yaml: " + e.getMessage()
                        + "; the Tailscale bridge is off");
                return new RexConfig(Tailscale.OFF, null);
            }
        }
        return new RexConfig(tailscale, range);
    }

    private static Tailscale tailscale(Object raw, Consumer<String> warn) {
        if (raw == null) return Tailscale.AUTO;
        if (raw instanceof Boolean b) return b ? Tailscale.ON : Tailscale.OFF;
        return switch (String.valueOf(raw).strip()) {
            case "auto" -> Tailscale.AUTO;
            case "true" -> Tailscale.ON;
            case "false" -> Tailscale.OFF;
            default -> {
                warn.accept("Ignoring " + KEY + ".tailscale in config.yaml (expected auto, true or false); the Tailscale bridge is off");
                yield Tailscale.OFF;
            }
        };
    }

    /** {@code first-last}, both ports from 1024 to 65535. */
    public static PortRange portRange(String text) {
        var value = text.strip();
        int dash = value.indexOf('-');
        if (dash <= 0 || dash == value.length() - 1) {
            throw new IllegalArgumentException("expected first-last, such as 41000-41999");
        }
        try {
            return new PortRange(Integer.parseInt(value.substring(0, dash).strip()),
                    Integer.parseInt(value.substring(dash + 1).strip()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("expected first-last, such as 41000-41999");
        }
    }
}
