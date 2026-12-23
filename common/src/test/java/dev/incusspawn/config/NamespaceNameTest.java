package dev.incusspawn.config;

import dev.incusspawn.util.TerminalText;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NamespaceNameTest {

    /** The type is the check: text a terminal would act on never becomes a namespace, and the refusal shows it safely. */
    @Test
    void aNameNobodyCheckedCannotBecomeOne() {
        var refused = assertThrows(IllegalArgumentException.class, () -> NamespaceName.of("git\u001b[2J"));
        assertEquals("'git [2J' is not a credential namespace (" + NamespaceName.RULE + ").", refused.getMessage());
        assertThrows(IllegalArgumentException.class, () -> NamespaceName.of(null));
        assertEquals("isx account add github", TerminalText.format("isx account add %s", NamespaceName.of("github")).text());
    }
}
