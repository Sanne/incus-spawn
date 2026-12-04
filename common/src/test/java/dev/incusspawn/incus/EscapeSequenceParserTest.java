package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EscapeSequenceParserTest {

    @Test
    void kittyEncodedMenuShortcutAndEscapeWork() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        var shortcut = "\033[118;1:1u".getBytes();
        assertEquals('v', parser.feed(shortcut, 0, shortcut.length).menuKey());
        var escape = "\033[27u".getBytes();
        assertEquals(27, parser.feed(escape, 0, escape.length).menuKey());
    }

    @Test
    void menuOwnsShortcutAndEscapeUntilRelease() {
        for (var key : new int[]{118, 27}) {
            var parser = new EscapeSequenceParser();
            parser.setMenuMode(true);
            var press = ("\033[" + key + ";;" + key + "u").getBytes();
            assertEquals(key, parser.feed(press, 0, press.length).menuKey());
            parser.setMenuMode(false);
            var release = ("\033[" + key + ";2:3u").getBytes();
            var input = ("x\033[" + key + ";1:2u" + new String(release) + "y").getBytes();
            assertArrayEquals("xy".getBytes(), parser.feed(input, 0, input.length).toForward());
            assertArrayEquals(release, parser.feed(release, 0, release.length).toForward());
        }
    }

    @Test
    void plainMenuShortcutCanHaveAnEncodedRelease() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        assertEquals('v', parser.feed(new byte[]{'v'}, 0, 1).menuKey());
        parser.setMenuMode(false);
        var input = "\033[118;1:3u".getBytes();
        assertEquals(0, parser.feed(input, 0, input.length).toForward().length);
    }

    @Test
    void kittyAlternateKeysOnShortcutPressAndReleaseAreRecognized() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        var pressWithBase = "\033[118::118;1:1u".getBytes();
        assertEquals('v', parser.feed(pressWithBase, 0, pressWithBase.length).menuKey());
        parser.setMenuMode(false);
        // Shift pressed before releasing 'v' reports shifted key 86 ('V') as :86.
        var shiftedRelease = "\033[118:86;2:3u".getBytes();
        assertEquals(0, parser.feed(shiftedRelease, 0, shiftedRelease.length).toForward().length);
        // Subsequent release no longer belongs to the menu and reaches the guest.
        assertArrayEquals(shiftedRelease, parser.feed(shiftedRelease, 0, shiftedRelease.length).toForward());
    }

    @Test
    void kittyAlternateKeysCapAndAssociatedText() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        var threeFields = "\033[118:1:2:3u".getBytes();
        assertEquals(0, parser.feed(threeFields, 0, threeFields.length).menuKey());
        var withText = "\033[118::118;1:1;118u".getBytes();
        assertEquals('v', parser.feed(withText, 0, withText.length).menuKey());
    }

    @Test
    void shiftedShortcutInTheMenuIsTheShiftedCharacterAndItsReleaseIsConsumed() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        // Shift+V with Caps Lock on: the lock does not change the shortcut.
        var press = "\033[118:86;66u".getBytes();
        assertEquals('V', parser.feed(press, 0, press.length).menuKey());
        parser.setMenuMode(false);
        var repeatAndRelease = "x\033[118:86;2:2u\033[118;2:3uy".getBytes();
        assertArrayEquals("xy".getBytes(), parser.feed(repeatAndRelease, 0, repeatAndRelease.length).toForward());
    }

    @Test
    void ctrlShiftOrAShiftWithoutItsCharacterIsNoMenuKey() {
        for (var params : new String[]{"118:86;6", "118;2", "118::118;2"}) {
            var parser = new EscapeSequenceParser();
            parser.setMenuMode(true);
            var press = ("\033[" + params + "u").getBytes();
            assertEquals(0, parser.feed(press, 0, press.length).menuKey(), params);
        }
    }

    @Test
    void kittyF12PressTogglesButRepeatAndReleaseAreConsumed() {
        for (boolean menu : new boolean[]{false, true}) {
            var parser = new EscapeSequenceParser();
            parser.setMenuMode(menu);
            for (var params : new String[]{"24;1", "24;193:1", "24;:1", "24;65:2", "24;129:3", "24;1", "24;256:3"}) {
                var prefix = ("\033[" + params).getBytes();
                assertEquals(0, parser.feed(prefix, 0, prefix.length).toForward().length);
                var result = parser.feed(new byte[]{'~'}, 0, 1);
                assertEquals(!params.endsWith(":2") && !params.endsWith(":3"), result.f12Detected());
                assertEquals(0, result.toForward().length);
                assertEquals(0, result.menuKey());
            }
        }
    }

    @Test
    void modifiedF12PressAndItsRepeatAndReleaseReachTheGuest() {
        for (boolean menu : new boolean[]{false, true}) {
            var parser = new EscapeSequenceParser();
            var plain = "\033[24~".getBytes();
            assertTrue(parser.feed(plain, 0, plain.length).f12Detected());
            parser.setMenuMode(menu);
            // The legacy press had no release. The new Ctrl+F12 press belongs to the guest,
            // even if Ctrl is lifted before F12.
            for (var sequence : new String[]{"\033[24;5:1~", "\033[24;5:2~", "\033[24;1:3~", "\033[24;5:3~"}) {
                var bytes = sequence.getBytes();
                assertArrayEquals(bytes, parser.feed(bytes, 0, bytes.length).toForward());
            }
        }
    }

    @Test
    void modifiedKeysAndKeyboardProtocolRepliesReachTheGuest() {
        var input = "\033[24;2~\033[24;69:1~\033[?3u\033[24;1u".getBytes();
        assertArrayEquals(input, new EscapeSequenceParser().feed(input, 0, input.length).toForward());
    }

    @Test
    void normalCharactersPassThrough() {
        var parser = new EscapeSequenceParser();
        var input = "hello".getBytes();
        var result = parser.feed(input, 0, input.length);
        assertFalse(result.f12Detected());
        assertEquals(0, result.menuKey());
        assertArrayEquals(input, result.toForward());
    }

    @Test
    void singleCharacterPassesThrough() {
        var parser = new EscapeSequenceParser();
        var result = parser.feed(new byte[]{0x61}, 0, 1); // 'a'
        assertFalse(result.f12Detected());
        assertArrayEquals(new byte[]{0x61}, result.toForward());
    }

    @Test
    void controlCharactersPassThrough() {
        var parser = new EscapeSequenceParser();
        // Ctrl+D = 0x04
        var result = parser.feed(new byte[]{0x04}, 0, 1);
        assertArrayEquals(new byte[]{0x04}, result.toForward());

        // Enter = 0x0D
        result = parser.feed(new byte[]{0x0D}, 0, 1);
        assertArrayEquals(new byte[]{0x0D}, result.toForward());

        // Newline = 0x0A
        result = parser.feed(new byte[]{0x0A}, 0, 1);
        assertArrayEquals(new byte[]{0x0A}, result.toForward());
    }

    @Test
    void f12DetectedInSingleRead() {
        var parser = new EscapeSequenceParser();
        // F12 = ESC [ 2 4 ~
        var input = new byte[]{0x1B, 0x5B, 0x32, 0x34, 0x7E};
        var result = parser.feed(input, 0, input.length);
        assertTrue(result.f12Detected());
        assertEquals(0, result.toForward().length);
    }

    @Test
    void f12DetectedAcrossReads() {
        var parser = new EscapeSequenceParser();

        // First read: ESC [
        var result = parser.feed(new byte[]{0x1B, 0x5B}, 0, 2);
        assertFalse(result.f12Detected());
        assertEquals(0, result.toForward().length); // buffering

        // Second read: 2 4 ~
        result = parser.feed(new byte[]{0x32, 0x34, 0x7E}, 0, 3);
        assertTrue(result.f12Detected());
    }

    @Test
    void nonF12CsiSequencePassesThrough() {
        var parser = new EscapeSequenceParser();
        // Up arrow = ESC [ A
        var input = new byte[]{0x1B, 0x5B, 0x41};
        var result = parser.feed(input, 0, input.length);
        assertFalse(result.f12Detected());
        assertArrayEquals(input, result.toForward());
    }

    @Test
    void textBeforeF12IsForwarded() {
        var parser = new EscapeSequenceParser();
        // "ab" then F12
        var input = new byte[]{0x61, 0x62, 0x1B, 0x5B, 0x32, 0x34, 0x7E};
        var result = parser.feed(input, 0, input.length);
        assertTrue(result.f12Detected());
        assertArrayEquals(new byte[]{0x61, 0x62}, result.toForward());
    }

    @Test
    void menuModeEscapeClosesMenu() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);

        // Bare ESC
        var result = parser.feed(new byte[]{0x1B}, 0, 1);
        assertEquals((byte) 0x1B, result.menuKey());
        assertFalse(result.f12Detected());
    }

    @Test
    void menuModeEscapeLeavesTheNextKeyUnconsumed() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);

        var result = parser.feed(new byte[]{0x1B, 'l'}, 0, 2);
        assertEquals((byte) 0x1B, result.menuKey());
        assertEquals(1, result.consumed());
    }

    @Test
    void menuModeShortcutReturned() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);

        var result = parser.feed(new byte[]{0x76}, 0, 1); // 'v'
        assertEquals((byte) 0x76, result.menuKey());
        assertFalse(result.f12Detected());
    }

    @Test
    void menuModeF12StillDetected() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);

        var input = new byte[]{0x1B, 0x5B, 0x32, 0x34, 0x7E};
        var result = parser.feed(input, 0, input.length);
        assertTrue(result.f12Detected());
    }

    @Test
    void menuModeArrowKeysConsumed() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);

        // Up arrow = ESC [ A — should be consumed (no menu key, no forward)
        var input = new byte[]{0x1B, 0x5B, 0x41};
        var result = parser.feed(input, 0, input.length);
        assertFalse(result.f12Detected());
        assertEquals(0, result.menuKey());
        assertEquals(0, result.toForward().length);
    }

    @Test
    void partialEscapeSequenceFlushedOnNonCsi() {
        var parser = new EscapeSequenceParser();
        // ESC followed by non-[ character (not a CSI sequence)
        var input = new byte[]{0x1B, 0x4F, 0x50}; // ESC O P (F1 in some terminals)
        var result = parser.feed(input, 0, input.length);
        assertFalse(result.f12Detected());
        // Should forward the entire sequence
        assertArrayEquals(input, result.toForward());
    }

    @Test
    void emptyInputReturnsEmpty() {
        var parser = new EscapeSequenceParser();
        var result = parser.feed(new byte[0], 0, 0);
        assertFalse(result.f12Detected());
        assertEquals(0, result.toForward().length);
        assertEquals(0, result.menuKey());
    }

    @Test
    void rapidNormalInputAfterNonF12Csi() {
        var parser = new EscapeSequenceParser();
        // CSI sequence (not F12) followed by normal text
        // ESC [ 1 ~ (Home key) then "abc"
        var input = new byte[]{0x1B, 0x5B, 0x31, 0x7E, 0x61, 0x62, 0x63};
        var result = parser.feed(input, 0, input.length);
        assertFalse(result.f12Detected());
        // Should forward the entire input (CSI + text)
        assertArrayEquals(input, result.toForward());
    }

    private static final byte[] F12 = {0x1B, 0x5B, 0x32, 0x34, 0x7E};

    @Test
    void aBareEscapeIsForwardedAtOnce() {
        // vim leaves insert mode on Esc: holding it until the next key delays that by a keystroke.
        var parser = new EscapeSequenceParser();
        var result = parser.feed(new byte[]{0x1B}, 0, 1);
        assertArrayEquals(new byte[]{0x1B}, result.toForward());

        result = parser.feed(new byte[]{0x61}, 0, 1);
        assertArrayEquals(new byte[]{0x61}, result.toForward());
    }

    @Test
    void bytesAfterF12InTheSameReadAreLeftForTheNextFeed() {
        // F12 then a shortcut typed fast enough to arrive in one read.
        var parser = new EscapeSequenceParser();
        var input = new byte[]{0x61, 0x1B, 0x5B, 0x32, 0x34, 0x7E, 0x76}; // a F12 v
        var result = parser.feed(input, 0, input.length);
        assertTrue(result.f12Detected());
        assertArrayEquals(new byte[]{0x61}, result.toForward());
        assertEquals(6, result.consumed());

        parser.setMenuMode(true);
        result = parser.feed(input, 6, 1);
        assertEquals((byte) 0x76, result.menuKey());
        assertEquals(1, result.consumed());
    }

    @Test
    void menuKeysAfterTheFirstInOneReadAreLeftForTheNextFeed() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        var input = new byte[]{0x78, 0x1B, 0x5B, 0x32, 0x34, 0x7E}; // x F12
        var result = parser.feed(input, 0, input.length);
        assertEquals((byte) 0x78, result.menuKey());
        assertEquals(1, result.consumed());

        result = parser.feed(input, 1, input.length - 1);
        assertTrue(result.f12Detected());
        assertEquals(5, result.consumed());
    }

    @Test
    void aReadWithoutAnEventIsConsumedWhole() {
        var parser = new EscapeSequenceParser();
        var input = "ls -l\r".getBytes();
        assertEquals(input.length, parser.feed(input, 0, input.length).consumed());
        assertEquals(F12.length, parser.feed(F12, 0, F12.length).consumed());
    }

    @Test
    void aLongCsiSequencePassesThroughIntact() {
        // An SGR mouse report, longer than the bytes the parser keeps to recognise F12.
        var parser = new EscapeSequenceParser();
        var input = "\033[<0;123;45M".getBytes();
        assertArrayEquals(input, parser.feed(input, 0, input.length).toForward());
    }

    @Test
    void anApplicationCursorKeyInTheMenuIsSwallowedWhole() {
        // Up arrow with application cursor keys on (vim, less): ESC O A. Neither closes the
        // menu nor leaves an "A" for the shell.
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        var input = new byte[]{0x1B, 0x4F, 0x41};
        var result = parser.feed(input, 0, input.length);
        assertEquals(0, result.menuKey());
        assertEquals(3, result.consumed());
        assertEquals(0, result.toForward().length);
    }

    @Test
    void altPrefixedF12ReachesTheGuestWhole() {
        var parser = new EscapeSequenceParser();
        var input = new byte[]{0x1B, 0x1B, 0x5B, 0x32, 0x34, 0x7E};
        var result = parser.feed(input, 0, input.length);
        assertFalse(result.f12Detected());
        assertArrayEquals(input, result.toForward());
        assertEquals(input.length, result.consumed());
    }

    @Test
    void abortedCsiImmediatelyBeforeF12ForwardsPartialAndDetectsF12() {
        var parser = new EscapeSequenceParser();
        var input = new byte[]{0x1B, 0x5B, 0x31, 0x1B, 0x5B, 0x32, 0x34, 0x7E};
        var result = parser.feed(input, 0, input.length);
        assertTrue(result.f12Detected());
        assertArrayEquals(new byte[]{0x1B, 0x5B, 0x31}, result.toForward());
        assertEquals(input.length, result.consumed());
    }

    @Test
    void twoBareEscapesInNormalModePassThroughIntact() {
        var parser = new EscapeSequenceParser();
        var input = new byte[]{0x1B, 0x1B};
        var result = parser.feed(input, 0, input.length);
        assertFalse(result.f12Detected());
        assertArrayEquals(input, result.toForward());
        assertEquals(2, result.consumed());
    }

    @Test
    void menuModeEscapeAfterAbortedCsiClosesMenu() {
        var parser = new EscapeSequenceParser();
        parser.setMenuMode(true);
        var input = new byte[]{0x1B, 0x5B, 0x31, 0x1B};
        var result = parser.feed(input, 0, input.length);
        assertEquals((byte) 0x1B, result.menuKey());
        assertEquals(input.length, result.consumed());
    }
}
