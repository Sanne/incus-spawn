package dev.incusspawn.config;

import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.TerminalText;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a command printed loses its credentials in every message it is put in (#3163). */
class PrintedTest {

    private static final String RAW = "fatal: could not read from https://bob:hunter2secret@git.example/x\n";
    private static final String SHOWN = "fatal: could not read from https://bob:<isx:redacted:url-credentials>@git.example/x";

    @Test
    void whateverMakesItTextScrubsIt() {
        var printed = Printed.of(RAW);
        assertEquals("Failed: " + SHOWN, "Failed: " + printed);
        assertEquals(SHOWN, String.valueOf(printed));
        assertEquals(SHOWN, "%s".formatted(printed));
        assertEquals(SHOWN, TerminalText.line(printed).toString());
        assertEquals(RAW, printed.forParsing());
    }

    /** A record's own toString, as a debug line or a test failure prints it, holds the streams too. */
    @Test
    void theResultAroundItIsScrubbedToo() {
        var result = new IncusClient.ExecResult(1, RAW, RAW);
        assertFalse(result.toString().contains("hunter2secret"), result.toString());
    }

    @Test
    void theErrorOfAFailedCommandIsScrubbed() {
        var failed = new IncusClient.ExecResult(128, "", RAW);
        var error = assertThrows(RuntimeException.class, () -> failed.assertSuccess("Failed to clone"));
        assertFalse(error.getMessage().contains("hunter2secret"), error.getMessage());
        assertTrue(error.getMessage().contains("Failed to clone"), error.getMessage());
    }

    /** The last line of a key cut from its header has no shape left, so it is taken from the whole, scrubbed. */
    @Test
    void aPartIsTakenFromTheScrubbedWhole() {
        var body = "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW";
        var key = Printed.of("-----BEGIN OPENSSH PRIVATE KEY-----\n" + body + "\n" + body + "\n");
        assertFalse(key.scrubbed().lastLines(1).text().contains(body), key.scrubbed().lastLines(1).text());
    }

    private static final String KEY_LINE = "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2";
    /** Kept apart from the words it frames, so that a secret scanner takes no literal here for a key. */
    private static final String ARMOUR = "-".repeat(5);
    private static final String KEY = ARMOUR + "BEGIN PRIVATE KEY" + ARMOUR + "\n" + (KEY_LINE + "\n").repeat(40)
            + "AAAAB3Nz==\n" + ARMOUR + "END PRIVATE KEY" + ARMOUR + "\n";
    private static final String NO_KEY = "<isx:redacted:private-key>";

    /** Wherever a cut falls in a private key, what is left of it is not shown (#3594). */
    @Test
    void aKeyThatLostItsBeginLineIsNotShown() {
        for (int cut : new int[] {5, 40, 60, 1500, KEY.length() - 60}) {
            assertEquals(NO_KEY + "\nfatal: it broke", Printed.endOf(KEY.substring(cut) + "fatal: it broke\n").toString(), "cut at " + cut);
        }
        // Killed while it printed the key, so the END line is missing too
        assertEquals(NO_KEY, Printed.endOf(KEY.substring(60, KEY.indexOf(ARMOUR + "END"))).toString());
        // An encrypted one's body comes after headers of its own
        assertEquals(NO_KEY, Printed.endOf("BEGIN\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,0A\n\n" + KEY_LINE + "\n" + KEY_LINE + "\n").toString());
        assertEquals("one\ntwo", Printed.endOf("cut\none\ntwo\n").toString(), "a text with no key is whole");
        var second = Printed.endOf("cut\none\n" + KEY + "two\n").toString();
        assertEquals("one\n" + NO_KEY + "\ntwo", second, "a whole key after the cut takes nothing before it");
    }

    /** A cut line that ends in both leaves the line feed, which must not hide the key's lines after it. */
    @Test
    void aKeyWithCarriageReturnsIsNotShownEither() {
        var body = (KEY_LINE + "\r\n").repeat(4);
        assertEquals(NO_KEY, Printed.endOf(body.substring(10)).toString());
        assertEquals(NO_KEY + "\nfatal: it broke", Printed.endOf(body.substring(10) + "AAAAB3Nz==\r\nfatal: it broke\r\n").toString());
        // As two terminals, one inside the other, print it
        assertEquals(NO_KEY, Printed.endOf(body.substring(10).replace("\r\n", "\r\r\n")).toString());
    }

    @Test
    void aGapKeepsTheLastRedrawOfAProgressBar() {
        var printed = Printed.endsOf("cloning\r 1%\r 2%\r https://bob:hun", "\n[a gap]\n", "ter2secret@git.example/x\r 98%\r 99%");
        assertEquals("[a gap]\n 99%", printed.toString(), "the first line shows its last redraw, which was cut");
    }

    /** A credential is not recognized by its start, so the last line a stop may have cut is not shown (#3597). */
    @Test
    void theLastLineOfAStoppedCommandIsLeftOutUnlessItIsAPrompt() {
        assertEquals("cloning", Printed.of("cloning\nhttps://bob:hun").unfinished().toString());
        assertEquals("", Printed.of("https://bob:hun").unfinished().toString());
        assertEquals("cloning\nhttps://bob:hun", Printed.of("cloning\nhttps://bob:hun").unfinished().forParsing());
        assertEquals("cloning", Printed.of("cloning\nhttps://bob:hun").unfinished().toScrub().strip());
        for (var whole : List.of("cloning\nPassword: ", "cloning\nPassword:\t", "cloning\ndone\n", "")) {
            assertEquals(whole.strip(), Printed.of(whole).unfinished().toString());
            assertEquals(whole.strip(), Printed.of(whole).unfinished().strip().toString(), "still known as whole once stripped");
        }
        assertEquals("two", Printed.endOf("ne\ntwo\nhttps://bob:hun").unfinished().toString(), "cut on both sides");
    }

    /** A guest command with no exit code may have lost the end of its output (#3597). */
    @Test
    void aGuestCommandWithNoExitCodeShowsNoLineThatMayBeCut() {
        var lost = new GuestExec.Outcome.Exited(-1, "", "cloning\nhttps://bob:hun", "Its operation was lost.").result();
        assertEquals("cloning", lost.stderr().toString());
        var failed = new GuestExec.Outcome.Exited(1, "", "cloning\nno line feed", null).result();
        assertEquals("cloning\nno line feed", failed.stderr().toString());
    }

    @Test
    void aGapInsideAKeyShowsNoneOfItAndKeepsTheRest() {
        var gap = "\n[a gap]\n";
        var printed = Printed.endsOf("before\n" + KEY.substring(0, 700), gap, KEY.substring(1500) + "after\n");
        assertEquals("before\n" + gap + NO_KEY + "\nafter", printed.toString());
        assertTrue(printed.forParsing().contains(KEY_LINE), "handed on as printed");
    }

    /** A key whose header is kept before the gap runs on after it, whatever its lines look like, as in a text that was not cut. */
    @Test
    void aKeyOpenAtAGapHidesWhatFollowsUpToItsEnd() {
        var gap = "\n[a gap]\n";
        for (var line : List.of("k".repeat(52), "Dec 24 host isx[1]: " + "k".repeat(64))) {
            for (var header : List.of(ARMOUR + "BEGIN PRIVATE KEY" + ARMOUR, ARMOUR + "BEGIN \u001b[1mPRIVATE KEY" + ARMOUR)) {
                var start = "one\n" + header + "\n" + line + "\n" + line.substring(0, 30);
                var body = "kkkk\n" + line + "\n" + line + "\n";
                var open = Printed.endsOf(start, gap, body + "last\n");
                var ended = Printed.endsOf(start, gap, body + ARMOUR + "END PRIVATE KEY" + ARMOUR + "\nlast\n");
                assertEquals("one\n" + gap + NO_KEY, open.toString());
                assertEquals("one\n" + gap + NO_KEY + "\nlast", ended.toString());
                assertEquals("one\n" + gap + NO_KEY, Printed.join(dev.incusspawn.util.BuildOutput.guestStreams(open, Printed.of("err"))).toString());
            }
        }
        var whole = Printed.endsOf(KEY + "one\ntw", gap, "o\nlast\n");
        assertEquals(NO_KEY + "\none\n" + gap + "last", whole.toString(), "a key that ended before the gap hides nothing after it");
        var header = Printed.endsOf(ARMOUR + "BEGIN PRIVATE KEY" + ARMOUR + "\nkk", gap, "kk\n" + "k".repeat(52) + "\n" + ARMOUR + "END PRIVATE KEY" + ARMOUR + "\nlast\n"
                + ARMOUR + "BEGIN PRIVATE KEY" + ARMOUR + "\n");
        assertFalse(Printed.join(header, Printed.of("k".repeat(52))).toString().contains("kk"), "one stream's key may run on in the next");
    }

    /** A log's last lines may start inside a key, whose BEGIN line {@code tail -n} left behind. */
    @Test
    void aLogsLastLinesShowNoneOfAKeyTheyStartInside() {
        var last = KEY.substring(KEY.indexOf('\n') + 1) + "after\n"; // 42 lines and one more
        assertEquals(NO_KEY + "\nafter", Printed.of(last).asLastLines(42).toString());
        assertEquals(NO_KEY, Printed.of(KEY.substring(0, KEY.indexOf(ARMOUR + "END"))).asLastLines(41).toString(), "said, not an empty log");
        assertEquals("b\nc", Printed.of("a\nb\nc\n").asLastLines(2).toString());
        assertEquals("b\nc", Printed.of("50%\ra\nb\nc\n").asLastLines(2).toString(), "a redraw is part of its line");
        assertEquals("a\nb", Printed.of("a\nb\n").asLastLines(2).toString(), "the whole log");
    }

    @Test
    void joinedPartsEachKnowTheirCut() {
        var joined = Printed.join(Printed.endOf("ter2secret@git.example/x\none\n"), Printed.of("two\n"), Printed.endOf("cret@h/x\nthree\n"));
        assertEquals("one\ntwo\nthree", joined.toString());
        var url = Printed.join(Printed.of("https://bob:hunter2"), Printed.of("secret@git.example/x"));
        assertFalse(url.toString().contains("hunter2"), "nothing was dropped between them: " + url);
        assertEquals("https://bob:hunter2secret@git.example/x", url.toScrub(), "raw, for one scrub of all of it");
    }

    @Test
    void theLastLineIsTakenOffWithoutForgettingTheCut() {
        assertEquals("bound", Printed.endOf("ter2secret@git.example/x\nbound\n0").withoutLastLine().toString());
        assertEquals(Printed.LINE_LEFT_OUT, Printed.endOf("ter2secret@git.example/x\n0").withoutLastLine().toString());
        assertEquals("one\n[a gap]\nbound", Printed.endsOf("one\ntw", "[a gap]\n", "o\nbound\n0").withoutLastLine().toString());
    }

    /** As {@link #aCutLineIsLeftOutAfterTheScrubSoNothingItHidesIsShown}, wherever else a line is left out, and for a key with no END line. */
    @Test
    void nothingAnyLeftOutLineHidesIsShown() {
        var hidden = "k".repeat(52);
        for (var line : List.of("parse key: " + ARMOUR + "BEGIN PRIVATE KEY" + ARMOUR, "sending Authorization: Bearer")) {
            var text = line + "\n" + hidden + "\n";
            for (var printed : List.of(Printed.endOf(text), Printed.endsOf("one\ntw", "\n[a gap]\n", text), Printed.of(text).asLastLines(1),
                    Printed.endOf(text).asLastLines(1), Printed.join(Printed.of("one\n"), Printed.endOf(text)),
                    Printed.endOf(text + "0").withoutLastLine())) {
                var streams = Printed.join(dev.incusspawn.util.BuildOutput.guestStreams(printed, printed)).toString();
                for (var shown : List.of(printed.toString(), printed.toScrub(), streams, printed.scrubbedBy(t -> SecretRedactor.scrubText(t, java.util.Map.of()).text()))) {
                    assertFalse(shown.contains(hidden) || shown.contains("parse") || shown.contains("sending"), shown);
                }
            }
        }
    }

    @Test
    void nothingPrintedIsEmpty() {
        assertEquals("", Printed.of(null).forParsing());
        assertTrue(Printed.of(" \n").isBlank());
    }

    @Test
    void anEndIsShownFromItsFirstWholeLineOrRedraw() {
        var cut = "ter2secret@git.example/x";
        assertEquals("fatal", Printed.endOf(cut + "\nfatal").toString());
        assertEquals("42%", Printed.endOf(cut + "\r 41%\r 42%").toString(), "a progress bar prints no line feed");
        assertEquals("fatal", Printed.endOf(cut + "\r\nfatal").toString());
        assertEquals(Printed.LINE_LEFT_OUT, Printed.endOf(cut).toString());
        assertEquals(Printed.LINE_LEFT_OUT, Printed.endOf(cut + "\r\n").toString());
    }

    /** A terminal ignores a carriage return in a title or a link, which may end on a later line. */
    @Test
    void aCarriageReturnInAControlStringIsNoRedraw() {
        var cut = "ter2secret@git.example/x";
        assertEquals("fatal", Printed.endOf(cut + "\u001b]0;a\rb\nc\u0007 more\nfatal").toString());
        assertEquals("fatal", Printed.endOf("\u001b]0;a\rb\nc\u0007" + cut + "\nfatal").toString());
    }

    /** The cut line may hold what the scrub knows the next lines by, so it goes only after the scrub. */
    @Test
    void aCutLineIsLeftOutAfterTheScrubSoNothingItHidesIsShown() {
        // Built here, so that no secret scanner takes a fixture for a key
        var armour = "-".repeat(5);
        var end = armour + "END PRIVATE KEY" + armour;
        var hidden = "k".repeat(52);
        var before = "https://bob:hunter2secret@git.example/x cannot parse: ";
        for (var shape : List.of(armour + "BEGIN PRIVATE KEY" + armour + "\n" + hidden + "\n" + hidden + "\n" + end,
                armour + "BEGIN PRIVATE KEY" + armour + "\r\n" + hidden + "\r\n" + end + "\r",
                armour + "BEGIN \u001b[1mPRIVATE KEY" + armour + "\n" + hidden + "\n" + end,
                "Authorization: Bearer\n" + hidden)) {
            var printed = before + shape + "\nfatal\n";
            for (int cut = 0; cut <= before.length(); cut++) {
                var shown = Printed.endOf(printed.substring(cut)).toString();
                assertFalse(shown.contains(hidden) || shown.contains("cannot parse"), "cut at " + cut + ": " + shown);
                assertTrue(shown.endsWith("fatal"), "cut at " + cut + ": " + shown);
            }
        }
    }
}
