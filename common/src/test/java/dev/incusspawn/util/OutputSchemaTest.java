package dev.incusspawn.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class OutputSchemaTest {

    private record Box(String name, Boolean ready, Long size, String note) {}

    private static final OutputSchema<Box> SCHEMA = OutputSchema.<Box>builder()
            .field("name", Box::name)
            .field("is_ready", Box::ready).optional()
            .field("note", Box::note)
            .field("disk_size", Box::size, b -> b.size() == null ? "-" : b.size() + "B").hidden().right()
            .build();

    private static final List<Box> ROWS = List.of(new Box("a", null, 1L, "first"), new Box("b", null, 200L, "second"));

    private static String print(OutputFormat format, String fields) {
        var bytes = new ByteArrayOutputStream();
        SCHEMA.select(format, fields).print(new PrintStream(bytes, true, StandardCharsets.UTF_8), ROWS);
        return bytes.toString(StandardCharsets.UTF_8).lines().map(String::stripTrailing).collect(Collectors.joining("\n"));
    }

    @Test
    void theDefaultTableLeavesOutHiddenAndEmptyOptionalColumns() {
        assertEquals("""
                NAME  NOTE
                a     first
                b     second""", print(OutputFormat.TABLE, null));
    }

    @Test
    void plainAndJsonPrintEveryFieldInTheDeclaredOrder() {
        assertEquals("a\t-\tfirst\t1\nb\t-\tsecond\t200", print(OutputFormat.PLAIN, null));
        assertEquals("{name=a, is_ready=null, note=first, disk_size=1}",
                SCHEMA.select(OutputFormat.JSON, null).records(ROWS).getFirst().toString());
    }

    @Test
    void aNamedColumnIsShownEvenWhenEmptyAndUnderItsOwnName() {
        assertEquals("""
                DISK SIZE  IS READY
                       1B  -
                     200B  -""", print(OutputFormat.TABLE, "disk_size,is_ready"));
        assertEquals("1\t-\n200\t-", print(OutputFormat.PLAIN, "disk_size,is_ready"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "size | unknown field 'size': expected name, is_ready, note and disk_size",
            "'' | --fields has an empty name in ''",
            "name, | --fields has an empty name in 'name,'",
            "name,name | --fields names 'name' twice",
            "+note | unknown field '+note': expected name, is_ready, note and disk_size"})
    void aWrongListIsRefused(String fields, String message) {
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> SCHEMA.select(OutputFormat.TABLE, fields)).getMessage());
    }

    @Test
    void aFieldNotPrintedIsNeverComputed() {
        var schema = OutputSchema.<Box>builder()
                .field("name", Box::name)
                .field("costly", b -> fail("computed"), b -> fail("rendered")).hidden()
                .build();
        for (var format : OutputFormat.values()) {
            var selection = schema.select(format, "name");
            assertTrue(selection.includes("costly", "name"));
            assertFalse(selection.includes("costly"));
            assertThrows(IllegalStateException.class, () -> selection.includes("name", "cost"), "a misspelled name");
            selection.print(new PrintStream(new ByteArrayOutputStream()), ROWS);
        }
    }
}
