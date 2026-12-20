package dev.incusspawn.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RexConfigTest {

    @Test
    void noSectionIsAuto() {
        var warnings = new ArrayList<String>();
        assertEquals(RexConfig.DEFAULT, RexConfig.of(null, warnings::add));
        assertEquals(RexConfig.Tailscale.AUTO, RexConfig.DEFAULT.tailscale());
        assertTrue(warnings.isEmpty());
    }

    @Test
    void eachValueIsRead() {
        var warnings = new ArrayList<String>();
        assertEquals(RexConfig.Tailscale.ON, RexConfig.of(Map.of("tailscale", true), warnings::add).tailscale());
        assertEquals(RexConfig.Tailscale.OFF, RexConfig.of(Map.of("tailscale", false), warnings::add).tailscale());
        assertEquals(RexConfig.Tailscale.AUTO, RexConfig.of(Map.of("tailscale", "auto"), warnings::add).tailscale());
        var range = RexConfig.of(Map.of("tailscale-port-range", "41000-41999"), warnings::add).portRange();
        assertEquals(new RexConfig.PortRange(41000, 41999), range);
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void anUnknownValueTurnsTheBridgeOff() {
        var warnings = new ArrayList<String>();
        assertEquals(RexConfig.Tailscale.OFF, RexConfig.of(Map.of("tailscale", "yes please"), warnings::add).tailscale());
        assertEquals(RexConfig.Tailscale.OFF, RexConfig.of("on", warnings::add).tailscale());
        assertEquals(2, warnings.size());
    }

    @Test
    void aWrongPortRangeTurnsTheBridgeOff() {
        // A mistyped range must not leave the bridge listening on ports the person did not choose.
        for (var wrong : new String[]{"80-90", "42000-41000", "41000", "a-b", "41000-70000"}) {
            var warnings = new ArrayList<String>();
            var config = RexConfig.of(Map.of("tailscale", true, "tailscale-port-range", wrong), warnings::add);
            assertEquals(RexConfig.Tailscale.OFF, config.tailscale(), wrong);
            assertNull(config.portRange(), wrong);
            assertEquals(1, warnings.size(), wrong);
        }
    }

    @Test
    void anUnknownKeyTurnsTheBridgeOff() {
        // A misspelt "tailscale: false" must not leave the default, auto, on.
        var warnings = new ArrayList<String>();
        var config = RexConfig.of(Map.of("tailscal", "false"), warnings::add);
        assertEquals(RexConfig.Tailscale.OFF, config.tailscale());
        assertTrue(warnings.getFirst().contains("did you mean 'tailscale'"), warnings.toString());
    }

    @Test
    void spawnConfigKeepsTheSection() throws Exception {
        var config = Jjq.spawnConfig("rex:\n  tailscale: false\n");
        assertEquals(RexConfig.Tailscale.OFF, config.rex(w -> fail(w)).tailscale());
        assertTrue(Jjq.toYaml(config).contains("rex:"), "the section is written back as it was");
    }

    @Test
    void aSubnetNeedsAPortForEachPositionBeforeItsBroadcast() {
        var slash22 = dev.incusspawn.incus.CidrUtils.parseCidr("10.1.0.0/22");
        assertEquals(255, RexConfig.PortRange.neededFor(dev.incusspawn.incus.CidrUtils.parseCidr("10.1.2.0/24")));
        assertEquals(1023, RexConfig.PortRange.neededFor(slash22));
        // isx's own range covers a /22
        assertTrue(RexConfig.DEFAULT_PORT_RANGE.size() >= RexConfig.PortRange.neededFor(slash22));
    }
}
