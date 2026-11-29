package dev.incusspawn.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;


import static org.junit.jupiter.api.Assertions.*;

class TerminalLinkTest {

    private static final String OSC8_OPEN = "\033]8;;";
    private static final String ST = "\033\\";
    private static final String OSC8_CLOSE = "\033]8;;" + ST;

    // Most of these check the OSC 8 form, which only an ANSI terminal gets.
    @BeforeEach
    void onATerminal() {
        BuildOutput.forceAnsi = true;
    }

    @AfterEach
    void detect() {
        BuildOutput.forceAnsi = null;
    }

    @Test
    void linkIsPlainOffATerminal() {
        BuildOutput.forceAnsi = false;
        assertEquals("https://example.com", TerminalLink.link("https://example.com"));
        assertEquals("Example (https://example.com)", TerminalLink.link("https://example.com", "Example"));
        assertEquals("see docs (https://example.com/docs) here",
                TerminalLink.linkify("see [docs](https://example.com/docs) here"));
    }

    @Test
    void linkUsesUrlAsDisplayText() {
        var result = TerminalLink.link("https://example.com");
        assertEquals(OSC8_OPEN + "https://example.com" + ST + "https://example.com" + OSC8_CLOSE, result);
    }

    @Test
    void linkWithLabel() {
        var result = TerminalLink.link("https://example.com", "Example");
        assertEquals(OSC8_OPEN + "https://example.com" + ST + "Example" + OSC8_CLOSE, result);
    }

    @Test
    void parseSegmentsPlainText() {
        var segments = TerminalLink.parseSegments("no links here");
        assertEquals(1, segments.size());
        assertInstanceOf(TerminalLink.Segment.Text.class, segments.getFirst());
        assertEquals("no links here", ((TerminalLink.Segment.Text) segments.getFirst()).text());
    }

    @Test
    void parseSegmentsBareUrl() {
        var segments = TerminalLink.parseSegments("visit https://example.com for info");
        assertEquals(3, segments.size());
        assertEquals("visit ", ((TerminalLink.Segment.Text) segments.get(0)).text());
        var link = (TerminalLink.Segment.Link) segments.get(1);
        assertEquals("https://example.com", link.url());
        assertEquals("https://example.com", link.label());
        assertEquals(" for info", ((TerminalLink.Segment.Text) segments.get(2)).text());
    }

    @Test
    void parseSegmentsMarkdownLink() {
        var segments = TerminalLink.parseSegments("see [the docs](https://example.com/docs) here");
        assertEquals(3, segments.size());
        assertEquals("see ", ((TerminalLink.Segment.Text) segments.get(0)).text());
        var link = (TerminalLink.Segment.Link) segments.get(1);
        assertEquals("https://example.com/docs", link.url());
        assertEquals("the docs", link.label());
        assertEquals(" here", ((TerminalLink.Segment.Text) segments.get(2)).text());
    }

    @Test
    void parseSegmentsStripsTrailingPunctuation() {
        var segments = TerminalLink.parseSegments("Go to https://example.com.");
        assertEquals(3, segments.size());
        var link = (TerminalLink.Segment.Link) segments.get(1);
        assertEquals("https://example.com", link.url());
        assertEquals(".", ((TerminalLink.Segment.Text) segments.get(2)).text());
    }

    @Test
    void parseSegmentsMultipleLinks() {
        var segments = TerminalLink.parseSegments("https://a.com and https://b.com");
        assertEquals(3, segments.size());
        assertEquals("https://a.com", ((TerminalLink.Segment.Link) segments.get(0)).url());
        assertEquals(" and ", ((TerminalLink.Segment.Text) segments.get(1)).text());
        assertEquals("https://b.com", ((TerminalLink.Segment.Link) segments.get(2)).url());
    }

    @Test
    void parseSegmentsUrlAtStartAndEnd() {
        var segments = TerminalLink.parseSegments("https://start.com");
        assertEquals(1, segments.size());
        assertEquals("https://start.com", ((TerminalLink.Segment.Link) segments.getFirst()).url());
    }

    @Test
    void linkifyPlainTextUnchanged() {
        assertEquals("no links here", TerminalLink.linkify("no links here"));
    }

    @Test
    void linkifyWrapsUrls() {
        var result = TerminalLink.linkify("visit https://example.com now");
        var expected = "visit " + TerminalLink.link("https://example.com") + " now";
        assertEquals(expected, result);
    }

    @Test
    void linkifyConvertsMarkdownLinks() {
        var result = TerminalLink.linkify("see [docs](https://example.com/docs) here");
        var expected = "see " + TerminalLink.link("https://example.com/docs", "docs") + " here";
        assertEquals(expected, result);
    }

    @Test
    void linkSanitizesControlChars() {
        var result = TerminalLink.link("https://example.com/\033evil", "cl\033ick");
        assertEquals(OSC8_OPEN + "https://example.com/evil" + ST + "click" + OSC8_CLOSE, result);
    }

    @Test
    void parseSegmentsSanitizesControlChars() {
        var segments = TerminalLink.parseSegments("see [cl\033ick](https://example.com/\033x)");
        var link = (TerminalLink.Segment.Link) segments.get(1);
        assertEquals("https://example.com/x", link.url());
        assertEquals("click", link.label());
    }

    @Test
    void linkStripsC1Controls() {
        // CSI, OSC and ST as single C1 characters start or end a sequence on terminals that honour them.
        var result = TerminalLink.link("https://example.com/\u009b31m\u009d0;x\u009c", "cl\u0085ick\u009f");
        assertEquals(OSC8_OPEN + "https://example.com/31m0;x" + ST + "click" + OSC8_CLOSE, result);
    }

    @Test
    void parseSegmentsStripsC1Controls() {
        var segments = TerminalLink.parseSegments("see [cl\u0080ick](https://example.com/\u009dx)");
        var link = (TerminalLink.Segment.Link) segments.get(1);
        assertEquals("https://example.com/x", link.url());
        assertEquals("click", link.label());
    }

    @Test
    void textOutsideLinksCannotDriveTheTerminal() {
        // Clear the screen, retitle the window, and an 8-bit CSI: none may reach the terminal (#1413).
        var attack = "a\033[2Jb\033]0;title\007c\u009b31md\u202Ee";
        assertEquals("a [2Jb ]0;title c 31md e", TerminalLink.linkify(attack));
        assertEquals("x " + TerminalLink.link("https://example.com") + " a [2Jb ]0;title c 31md e",
                TerminalLink.linkify("x https://example.com " + attack));
        var segments = TerminalLink.parseSegments(attack + " [docs](https://example.com) " + attack);
        assertEquals("a [2Jb ]0;title c 31md e ", ((TerminalLink.Segment.Text) segments.get(0)).text());
        assertEquals(" a [2Jb ]0;title c 31md e", ((TerminalLink.Segment.Text) segments.get(2)).text());
    }

    @Test
    void plainTextSpacesControlsButLineFeedsAndTabs() {
        assertEquals("a\tb \nc ", TerminalLink.plainText("a\tb\r\nc\033"));
        assertEquals("first second", TerminalLink.plainText("first\u2028second"));
        assertEquals("a\tb", TerminalLink.parseSegments("a\tb").getFirst() instanceof TerminalLink.Segment.Text t
                ? t.text() : null);
    }

    @Test
    void linkStripsBidiOverrides() {
        // U+202E would draw the rest of the label, and the line after it, right to left.
        var result = TerminalLink.link("https://example.com/", "safe\u202Etxt.exe\u2066");
        assertEquals(OSC8_OPEN + "https://example.com/" + ST + "safetxt.exe" + OSC8_CLOSE, result);
    }

    @Test
    void sanitizeKeepsPrintableNonAscii() {
        var result = TerminalLink.link("https://example.com/caf\u00e9", "\u00a0caf\u00e9 \u65e5\u672c");
        assertEquals(OSC8_OPEN + "https://example.com/caf\u00e9" + ST + "\u00a0caf\u00e9 \u65e5\u672c" + OSC8_CLOSE,
                result);
    }

    @Test
    void parseSegmentsHttpUrl() {
        var segments = TerminalLink.parseSegments("http://insecure.com");
        assertEquals(1, segments.size());
        assertEquals("http://insecure.com", ((TerminalLink.Segment.Link) segments.getFirst()).url());
    }

    @Test
    void parseSegmentsUrlWithQueryAndFragment() {
        var segments = TerminalLink.parseSegments("https://example.com/path?q=1&a=2#section");
        assertEquals(1, segments.size());
        var link = (TerminalLink.Segment.Link) segments.getFirst();
        assertEquals("https://example.com/path?q=1&a=2#section", link.url());
    }
}
