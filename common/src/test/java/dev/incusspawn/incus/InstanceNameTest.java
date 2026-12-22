package dev.incusspawn.incus;

import dev.incusspawn.util.TerminalText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceNameTest {

    @ParameterizedTest
    @ValueSource(strings = {"a", "tpl-java", "Tpl-9-ok", "1a", "a1",
            "abcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghij123"})
    void namesIncusAccepts(String name) {
        assertTrue(InstanceName.isValid(name), name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-a", "a-", "tpl-", "7", "123", "tpl_java", "tpl.java", "tpl java", "tpl-\u001b[2J",
            "abcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghij1234"})
    void namesIncusRefuses(String name) {
        assertFalse(InstanceName.isValid(name), name);
    }

    @Test
    void nullIsNoName() {
        assertFalse(InstanceName.isValid(null));
    }

    /** The type is the check: text a terminal would act on never becomes a name, and the refusal shows it safely. */
    @Test
    void aNameNobodyCheckedCannotBecomeOne() {
        var refused = assertThrows(IllegalArgumentException.class, () -> InstanceName.of("tpl-\u001b[2J"));
        assertTrue(refused.getMessage().startsWith("'tpl- [2J' is not an instance name"), refused.getMessage());
        assertEquals("isx shell my-box", TerminalText.format("isx shell %s", InstanceName.of("my-box")).text());
    }
}
