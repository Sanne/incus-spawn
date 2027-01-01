package dev.incusspawn.util;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The fields of a listing command, each declared once for {@code table}, {@code plain},
 * {@code json} and {@code --fields} (#3938, design/terminal.md "One schema per listing").
 *
 * <p>A field has one name: the key of {@code json}, what {@code --fields} takes, and, in upper
 * case with spaces, the table's header. So no format can call it something else. The declared
 * order is the order of {@code plain} and {@code json}, which is a contract: add a field at the
 * end, never rename, remove or reorder one ({@link OutputFormat}).
 *
 * <p>Only the selected fields' functions run. A command {@link #select}s before it gathers
 * anything, and asks {@link Selection#includes} whether a source is needed at all.
 */
public final class OutputSchema<T> {

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9]*(_[a-z0-9]+)*");

    private record Field<T>(String name, Function<T, ?> value, Function<T, ?> cell,
                            boolean hidden, boolean optional, boolean right) {
        String header() {
            return name.toUpperCase(Locale.ROOT).replace('_', ' ');
        }
    }

    private final Map<String, Field<T>> fields;

    private OutputSchema(Map<String, Field<T>> fields) {
        this.fields = fields;
    }

    public static <T> Builder<T> builder() {
        return new Builder<>();
    }

    /** Declares fields in order; a modifier applies to the field declared last. */
    public static final class Builder<T> {
        private final Map<String, Field<T>> fields = new LinkedHashMap<>();
        private Field<T> last;

        private Builder() {}

        /** A field whose table cell is its value: {@code -} for none, {@code yes} or {@code no} for a boolean. */
        public Builder<T> field(String name, Function<T, ?> value) {
            return field(name, value, row -> plainCell(value.apply(row)));
        }

        /** A field the table words in its own way: {@code cell} gives a {@link Report.Cell} or plain text. */
        public Builder<T> field(String name, Function<T, ?> value, Function<T, ?> cell) {
            if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("Not a field name: " + name);
            if (fields.containsKey(name)) throw new IllegalArgumentException("Field declared twice: " + name);
            return set(new Field<>(name, value, cell, false, false, false));
        }

        /** Left out of the table unless {@code --fields} names it. */
        public Builder<T> hidden() {
            return set(new Field<>(last.name, last.value, last.cell, true, last.optional, last.right));
        }

        /** Left out of the default table when no row has a value in it, never when {@code --fields} names it. */
        public Builder<T> optional() {
            return set(new Field<>(last.name, last.value, last.cell, last.hidden, true, last.right));
        }

        /** Right-aligned in the table, for numbers and sizes. */
        public Builder<T> right() {
            return set(new Field<>(last.name, last.value, last.cell, last.hidden, last.optional, true));
        }

        private Builder<T> set(Field<T> field) {
            fields.put(field.name, field);
            last = field;
            return this;
        }

        public OutputSchema<T> build() {
            if (fields.values().stream().allMatch(f -> f.hidden || f.optional)) {
                throw new IllegalStateException("No field is always shown in the default table");
            }
            return new OutputSchema<>(new LinkedHashMap<>(fields));
        }
    }

    private static Object plainCell(Object value) {
        return switch (value) {
            case null -> "-";
            case Boolean b -> b ? "yes" : "no";
            case Collection<?> c -> c.isEmpty() ? "-" : c.stream().map(String::valueOf).collect(Collectors.joining(", "));
            default -> value;
        };
    }

    /** Every field's name, in order. */
    public List<String> fieldNames() {
        return List.copyOf(fields.keySet());
    }

    /**
     * What {@code --fields} asks for in {@code format}: exactly the fields it names, in that order.
     * {@code null} (not given) is the format's default: the table's own columns, or every field.
     *
     * @throws IllegalArgumentException naming what is wrong with the option
     */
    public Selection<T> select(OutputFormat format, String option) {
        if (option == null) {
            boolean table = format == OutputFormat.TABLE;
            var shown = fields.values().stream().filter(f -> !table || !f.hidden).toList();
            return new Selection<>(fields.keySet(), format, shown, shown.stream().filter(Field::optional).toList());
        }
        var chosen = new ArrayList<Field<T>>();
        for (var token : option.split(",", -1)) {
            var name = token.strip();
            if (name.isEmpty()) throw new IllegalArgumentException("--fields has an empty name in '" + option + "'");
            var field = fields.get(name);
            if (field == null) {
                throw new IllegalArgumentException("unknown field '" + name + "': expected " + OutputFormat.andList(fieldNames()));
            }
            if (chosen.contains(field)) throw new IllegalArgumentException("--fields names '" + name + "' twice");
            chosen.add(field);
        }
        return new Selection<>(fields.keySet(), format, chosen, List.of());
    }

    /** The fields one run prints, in order, and the format it prints them in. */
    public static final class Selection<T> {
        private final OutputFormat format;
        private final List<Field<T>> fields;
        private final List<String> optional;
        private final Set<String> declared;

        private Selection(Set<String> declared, OutputFormat format, List<Field<T>> fields, List<Field<T>> optional) {
            this.format = format;
            this.declared = declared;
            this.fields = List.copyOf(fields);
            this.optional = optional.stream().map(Field::header).toList();
        }

        /**
         * Whether any of {@code names} is printed, so whether what they come from is needed.
         *
         * @throws IllegalStateException for a name the schema does not declare: false would skip
         *                               the source of a field that is printed
         */
        public boolean includes(String... names) {
            var wanted = List.of(names);
            for (var name : wanted) {
                if (!declared.contains(name)) throw new IllegalStateException("Not a field of this schema: " + name);
            }
            return fields.stream().anyMatch(f -> wanted.contains(f.name));
        }

        /** Prints {@code rows}, running the functions of the selected fields alone. */
        public void print(PrintStream out, List<? extends T> rows) {
            if (format != OutputFormat.TABLE) {
                format.print(out, records(rows));
                return;
            }
            var headers = fields.stream().map(Field::header).toArray(String[]::new);
            var table = Report.table(headers[0], Arrays.copyOfRange(headers, 1, headers.length))
                    .optional(optional.toArray(String[]::new))
                    .right(fields.stream().filter(Field::right).map(Field::header).toArray(String[]::new));
            for (var row : rows) table.row(fields.stream().map(f -> (Object) f.cell.apply(row)).toArray());
            table.print(out);
        }

        /** {@code rows} as {@code plain} and {@code json} print them: ordered maps of field name to value. */
        public List<Map<String, Object>> records(List<? extends T> rows) {
            var records = new ArrayList<Map<String, Object>>(rows.size());
            for (var row : rows) {
                var record = new LinkedHashMap<String, Object>();
                for (var field : fields) record.put(field.name, field.value.apply(row));
                records.add(record);
            }
            return records;
        }
    }
}
