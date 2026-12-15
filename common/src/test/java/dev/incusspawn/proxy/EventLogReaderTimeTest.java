package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link EventLogReader#time} reads a line's time as {@link Instant#parse} does, or refuses it as it does. */
class EventLogReaderTimeTest {

    @Test
    void whatInstantWritesIsReadBackToTheNanosecond() {
        var random = new Random(7);
        for (int i = 0; i < 20_000; i++) {
            // Year 0000 to 9999, with each length of fraction Instant.toString writes
            long second = -62_167_219_200L + (long) (random.nextDouble() * 315_569_520_000L);
            int nanos = switch (i % 4) {
                case 0 -> 0;
                case 1 -> random.nextInt(1000) * 1_000_000;
                case 2 -> random.nextInt(1_000_000) * 1000;
                default -> random.nextInt(1_000_000_000);
            };
            var at = Instant.ofEpochSecond(second, nanos);
            assertEquals(at, EventLogReader.time(at.toString()), at.toString());
        }
    }

    @Test
    void everyOtherTextIsReadOrRefusedAsInstantParseDoes() {
        for (var text : List.of(
                "2026-12-01T09:30:00Z", "2026-12-01T09:30:00.1Z", "2026-12-01T09:30:00.123456789Z", "2026-12-01T09:30:00.000000001Z",
                "2024-02-29T23:59:59Z", "2026-02-29T00:00:00Z", "2026-04-31T00:00:00Z", "2026-13-01T00:00:00Z", "2026-00-10T00:00:00Z",
                "2026-12-00T00:00:00Z", "2026-12-31T24:00:00Z", "2026-12-31T23:59:60Z", "2026-06-30T23:59:60Z", "2026-12-01T25:00:00Z",
                "2026-12-01T09:60:00Z", "2026-12-01T09:30:61Z", "2026-12-01T09:30:00.Z", "2026-12-01T09:30:00.1234567890Z",
                "2026-12-01T09:30Z", "2026-12-01t09:30:00z", "2026-12-01T09:30:00+01:00", "2026-12-01T09:30:00", "2026-12-01 09:30:00Z",
                "+12026-12-01T09:30:00Z", "-0001-12-01T09:30:00Z", "0000-01-01T00:00:00Z", "9999-12-31T23:59:59.999999999Z",
                "2026-1\uFF12-01T09:30:00Z", "2026-12-01T09:30:0xZ", "2026-12-01T09:30:00,5Z", "2026-12-01T-9:30:00Z", "20261201T093000Z",
                "", "Z", "now", "2026-12-01T09:30:00.123Z ", " 2026-12-01T09:30:00Z")) {
            Instant expected;
            try {
                expected = Instant.parse(text);
            } catch (DateTimeParseException refused) {
                assertThrows(DateTimeParseException.class, () -> EventLogReader.time(text), text);
                continue;
            }
            assertEquals(expected, EventLogReader.time(text), text);
        }
    }
}
