package dev.incusspawn.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** {@code host-write-tuning:} in config.yaml keeps a person's no to doctor's offer (#3370). */
class HostWriteTuningTest {

    @Test
    void absentOrTrueOffers() {
        assertEquals(HostWriteTuning.OFFER, HostWriteTuning.of(null, w -> fail(w)));
        assertEquals(HostWriteTuning.OFFER, HostWriteTuning.of(Map.of("offer", true), w -> fail(w)));
    }

    @Test
    void falseIsTheNo() {
        assertEquals(HostWriteTuning.DECLINED, HostWriteTuning.of(Map.of("offer", false), w -> fail(w)));
    }

    @Test
    void aWrongSectionOffersWithAWarning() {
        var warnings = new ArrayList<String>();
        assertEquals(HostWriteTuning.OFFER, HostWriteTuning.of(Map.of("ofer", false), warnings::add));
        assertEquals(HostWriteTuning.OFFER, HostWriteTuning.of(Map.of("offer", "nope"), warnings::add));
        assertEquals(HostWriteTuning.OFFER, HostWriteTuning.of("no", warnings::add));
        assertEquals(3, warnings.size(), warnings.toString());
    }

    @Test
    void theNoRoundTripsThroughConfigYaml() throws Exception {
        var config = Jjq.spawnConfig("{}");
        config.useHostWriteTuning(HostWriteTuning.DECLINED);
        var yaml = Jjq.toYaml(config);
        assertTrue(yaml.contains("host-write-tuning:"), yaml);
        assertEquals(HostWriteTuning.DECLINED, Jjq.spawnConfig(yaml).hostWriteTuning(w -> fail(w)));

        config.useHostWriteTuning(HostWriteTuning.OFFER);
        assertFalse(Jjq.toYaml(config).contains("host-write-tuning"));
    }
}
