package dev.incusspawn.config;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JSON another program wrote (Jjq.parseForeign): a lone surrogate escape, which JSON.stringify
 * writes for a string cut inside a pair, reads as U+FFFD, and nothing else that strict parsing
 * refuses is let through. Each refusal names the source and says what is wrong and where.
 */
class JjqForeignJsonTest {

    @Test
    void aLoneSurrogateEscapeReadsAsTheReplacementCharacter() {
        var read = Jjq.parseForeign("{\"a\":\"cut \\ud83d\",\"b\":\"\\ude00 x\",\"c\\ud800\":\"\\ud83d\\ud83d\"}", "x.json");
        assertEquals("cut \ufffd", read.path("a").asText());
        assertEquals("\ufffd x", read.path("b").asText());
        assertEquals("\ufffd\ufffd", read.path("c\ufffd").asText(), "a key too, and a high followed by a high");
    }

    @Test
    void aPairAndAnEscapedBackslashAreKept() {
        var read = Jjq.parseForeign("{\"a\":\"\\ud83d\\ude00 \\\\ud800 \\ud800\"}", "x.json");
        assertEquals("\ud83d\ude00 \\ud800 \ufffd", read.path("a").asText());
    }

    @Test
    void bytesAreReadTheSameWayAroundOtherUtf8() {
        var json = "{\"é\":\"ü \\ud83d 😀\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals("ü \ufffd 😀", Jjq.parseForeign(json, "x.json").path("é").asText());
        assertEquals("ü \ufffd 😀", Jjq.parseForeignLazily(json, "x.json").path("é").asText());
    }

    @Test
    void aCleanDocumentIsReadAsIs() {
        assertEquals(JqValues.parseStrict("{\"a\":[1,\"\\u00e9\"]}"), Jjq.parseForeign("{\"a\":[1,\"\\u00e9\"]}", "x.json"));
    }

    /** What parseForeign recognises; if jjq rewords it, the lenient path stops and the tests above fail too. */
    @Test
    void strictParsingStillRefusesALoneSurrogate() {
        var e = assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict("{\"a\":\"\\ud83d\"}"));
        assertTrue(e.getMessage().startsWith("Unpaired surrogate escape"), e.getMessage());
    }

    @Test
    void everyOtherMalformationIsRefusedSayingWhatAndWhere() {
        assertRefused("{\"a\":\"\\q\"}", "Invalid escape '\\q' at line 1, column 8");
        assertRefused("{\"a\":\"x\"", "Unterminated object at line 1, column 9");
        assertRefused("{\"a\":1} x", "Unexpected trailing content after JSON value at line 1, column 9");
        assertRefused("{\"a\":\"x}", "Unterminated string at line 1, column 9");
        assertRefused("{\"a\":\"\\u\uFF24800\"}", "Invalid \\u escape sequence at line 1, column 9");
        assertRefused("{\"a\":1,\"a\":2}", "Duplicate key \"a\" at line 1, column 8");
        assertRefused("{\n\"a\":\ntru}", "Invalid literal at line 3, column 1");
    }

    @Test
    void aLoneSurrogateDoesNotExcuseAnotherFault() {
        // The replacement keeps every length, so the position is the one in the document as written
        assertRefused("{\"a\":\"\\ud83d\",\"b\":\"\\q\"}", "Invalid escape '\\q' at line 1, column 21");
        assertRefused("{\"a\":\"\\ud83d\"} x", "Unexpected trailing content after JSON value at line 1, column 16");
        assertRefused("{\"a\":\"\\ud83d", "Unterminated string at line 1, column 13");
    }

    @Test
    void invalidUtf8IsRefusedWithOrWithoutALoneSurrogate() {
        var bad = new byte[] {'{', '"', 'a', '"', ':', '"', (byte) 0xC3, '"', '}'};
        var e = assertThrows(IllegalArgumentException.class, () -> Jjq.parseForeign(bad, "x.json"));
        assertEquals("x.json is not valid JSON: Invalid UTF-8 at line 1, column 7", e.getMessage());

        var both = "{\"a\":\"\\ud83d\",\"b\":\"_\"}".getBytes(StandardCharsets.ISO_8859_1);
        both[both.length - 3] = (byte) 0xC3;
        var again = assertThrows(IllegalArgumentException.class, () -> Jjq.parseForeign(both, "x.json"));
        assertTrue(again.getMessage().startsWith("x.json is not valid JSON: Invalid UTF-8 at line 1"), again.getMessage());
    }

    /** Cut anywhere, a document is refused as a copy of it would be, whatever the array holds around it. */
    @Test
    void aPartOfAnArrayIsReadAsIfItWereAllThereIs() {
        var json = "{\"é\":\"\\ud83d\\ude00 \\ud83d 😀\",\"a\\n\":[12.5e1,true,null,{}]}".getBytes(StandardCharsets.UTF_8);
        var array = ("[\"" + "x".repeat(9) + new String(json, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        int offset = array.length - json.length;
        for (int length = 0; length <= json.length; length++) {
            var copy = Arrays.copyOf(json, length);
            int at = length;
            assertEquals(outcome(() -> Jjq.parseForeign(copy, "x.json")),
                    outcome(() -> Jjq.parseForeign(array, offset, at, "x.json")), "cut to " + length + " bytes");
        }
        assertEquals("😀 \ufffd 😀", Jjq.parseForeign(array, offset, json.length, "x.json").path("é").asText());
    }

    private static String outcome(Supplier<JqValue> parse) {
        try {
            return JqValues.serialize(parse.get());
        } catch (IllegalArgumentException refused) {
            return refused.getMessage();
        }
    }

    @Test
    void theMessageNeverQuotesTheDocument() {
        var e = assertThrows(IllegalArgumentException.class, () -> Jjq.parseForeign("{\"secret\":\"s3cr3t\"} x", "x.json"));
        assertFalse(e.getMessage().contains("s3cr3t"), e.getMessage());
        for (var pasted : new String[] {"{\"key\":sk-s3cr3t}", "{\"key\":\"k\" sk-s3cr3t}", "{sk-s3cr3t}", "[1 s3cr3t]", "s3cr3t"}) {
            var refused = assertThrows(IllegalArgumentException.class, () -> Jjq.parseForeign(pasted, "x.json"), pasted);
            assertFalse(refused.getMessage().contains("s3cr"), refused.getMessage());
        }
        assertNull(e.getCause(), "jjq's own message quotes the document, so a stack trace would too");
        assertTrue(e.getStackTrace()[0].getClassName().startsWith("io.hyperfoil.tools.jjq"), "where jjq refused");
    }

    /** jjq copies a raw control character in a string through, so a message would span two lines. */
    @Test
    void aJsonLineHoldsNoRawControlCharacter() {
        for (char c = 0; c < 0x20; c++) {
            var json = "{\"é\":[\"a" + c + "é\"],\"k" + c + "\":\"\\n" + c + "\"}";
            var line = new String(Jjq.toJsonLine(Jjq.parseForeign(json, "x.json")), StandardCharsets.UTF_8);
            assertEquals(line, new String(Jjq.toJsonLine(Jjq.parseForeignLazily(
                    json.getBytes(StandardCharsets.UTF_8), "x.json")), StandardCharsets.UTF_8));
            assertTrue(line.chars().allMatch(b -> b >= 0x20), "U+00" + Integer.toHexString(c) + ": " + line);
            var read = JqValues.parseStrict(line);
            assertEquals("a" + c + "é", read.path("é").asList().getFirst().asText());
            assertEquals("\n" + c, read.path("k" + c).asText());
        }
    }

    /** Most of a large message may be such characters, and its reader bounds the line's length. */
    @Test
    void aJsonLineUsesTheShortEscapes() {
        assertEquals("\"\\b\\t\\n\\f\\r\\u0001\"",
                new String(Jjq.toJsonLine(JqValues.parseStrict("\"\b\t\n\f\r\u0001\"")), StandardCharsets.UTF_8));
    }

    private static void assertRefused(String json, String why) {
        var e = assertThrows(IllegalArgumentException.class, () -> Jjq.parseForeign(json, "x.json"), json);
        assertEquals("x.json is not valid JSON: " + why, e.getMessage(), json);
        var bytes = assertThrows(IllegalArgumentException.class,
                () -> Jjq.parseForeign(json.getBytes(StandardCharsets.UTF_8), "x.json"), json);
        assertEquals("x.json is not valid JSON: " + why, bytes.getMessage(), json);
        var lazily = assertThrows(IllegalArgumentException.class,
                () -> Jjq.parseForeignLazily(json.getBytes(StandardCharsets.UTF_8), "x.json"), json);
        assertEquals("x.json is not valid JSON: " + why, lazily.getMessage(), json);
    }
}
