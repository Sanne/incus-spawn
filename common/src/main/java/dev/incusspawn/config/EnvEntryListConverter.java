package dev.incusspawn.config;

import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.ValueConverter;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * {@code ValueConverter} for a list of structured env entries. A plain shell
 * string such as {@code export FOO=bar} is rejected with the structured equivalent.
 */
public class EnvEntryListConverter implements ValueConverter<List<EnvEntry>> {

    private static final String NAME_REGEX = "[a-zA-Z_][a-zA-Z0-9_]*";
    static final Pattern VALID_NAME = Pattern.compile(NAME_REGEX);
    private static final Pattern EXPORT_LINE =
            Pattern.compile("\\s*(?:export\\s+)?(" + NAME_REGEX + ")=(.*)");
    private static final String EXPECTED_STRATEGIES = Arrays.stream(EnvEntry.Strategy.values())
            .map(EnvEntry.Strategy::wireName)
            .collect(Collectors.joining(", "));

    @Override
    public List<EnvEntry> fromJqValue(JqValue value) {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) {
            throw new JqMapperException("Expected array for env field");
        }
        var result = new ArrayList<EnvEntry>();
        for (var entry : value.asList()) {
            if (entry.isString()) {
                throw new JqMapperException(shellStringError(entry.asText()));
            }
            if (!entry.isObject()) {
                throw new JqMapperException("Unexpected token in env array");
            }
            result.add(parseStructuredEntry(entry));
        }
        return result;
    }

    private static EnvEntry parseStructuredEntry(JqValue entry) {
        String name = null;
        String entryValue = null;
        EnvEntry.Strategy strategy = EnvEntry.Strategy.SET;
        String separator = " ";
        var unknown = new ArrayList<String>();
        for (var field : entry.asMap().entrySet()) {
            // Every field is a single value: a list or mapping is refused, never read as text.
            if (field.getValue().isContainer()) {
                throw new JqMapperException("Env entry field '" + field.getKey() + "' must be a single value");
            }
            switch (field.getKey()) {
                // As written, like Jackson's getText(): 'name: on' is on, not true
                case "name" -> name = field.getValue().isNull() ? null : Jjq.text(field.getValue());
                // An empty 'value:' sets the variable empty
                case "value" -> entryValue = field.getValue().isNull() ? "" : Jjq.text(field.getValue());
                case "strategy" -> {
                    var strategyStr = field.getValue().isNull() ? "" : field.getValue().asText();
                    var resolved = EnvEntry.Strategy.fromWireName(strategyStr);
                    if (resolved == null) {
                        throw new JqMapperException("Unknown env strategy '" + strategyStr
                                + "'; expected one of: " + EXPECTED_STRATEGIES);
                    }
                    strategy = resolved;
                }
                case "separator" -> {
                    // An empty 'separator:' is the default, as if it were absent
                    if (!field.getValue().isNull()) separator = Jjq.text(field.getValue());
                }
                default -> unknown.add(field.getKey());
            }
        }
        if (name == null || name.isBlank()) {
            throw new JqMapperException("Structured env entry requires a 'name' field");
        }
        if (!VALID_NAME.matcher(name).matches()) {
            throw new JqMapperException("Invalid env var name '" + name + "'; must match " + NAME_REGEX);
        }
        if (entryValue == null) {
            throw new JqMapperException("Structured env entry '" + name + "' requires a 'value' field");
        }
        if (entryValue.indexOf('\n') >= 0 || entryValue.indexOf('\r') >= 0) {
            throw new JqMapperException("Env var '" + name
                    + "' value must not contain newline or carriage return characters");
        }
        var result = switch (strategy) {
            case SET -> EnvEntry.set(name, entryValue);
            case SET_IF_UNSET -> EnvEntry.setIfUnset(name, entryValue);
            case PREPEND -> EnvEntry.prepend(name, entryValue, separator);
            case APPEND -> EnvEntry.append(name, entryValue, separator);
        };
        unknown.forEach(result::addUnknownKey);
        return result;
    }

    static String shellStringError(String line) {
        var msg = new StringBuilder("Env entry '").append(line)
                .append("' is a shell string, which is not supported; use a structured entry");
        var m = EXPORT_LINE.matcher(line);
        if (m.matches()) {
            msg.append(":\n  - name: ").append(m.group(1))
                    .append("\n    value: ").append(m.group(2));
        } else {
            msg.append(" with 'name' and 'value'");
        }
        return msg.toString();
    }

    @Override
    public JqValue toJqValue(List<EnvEntry> value) {
        if (value == null) return JqArray.arrayBuilder().build();
        var builder = JqArray.arrayBuilder();
        for (var entry : value) {
            var obj = JqObject.builder(4);
            obj.put("name", entry.getName());
            obj.put("value", entry.getValue());
            obj.put("strategy", entry.getStrategy().wireName());
            obj.put("separator", entry.getSeparator());
            builder.add(obj.build());
        }
        return builder.build();
    }
}
