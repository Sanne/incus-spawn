package dev.incusspawn.config;

import dev.incusspawn.util.OutputFormat;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * A YAML file refused because a value in it reads as a number with an exponent beyond 10,000, which
 * jjq refuses to convert without saying where it is (#3242). A token or a short commit id without
 * quotes can read as one: {@code 7e12345}.
 */
final class HugeNumber extends IOException {

    /** @param line where the value is, or 0 when its text is on several lines */
    private record Place(String path, int line) {}

    private final List<Place> places;

    private HugeNumber(List<Place> places, IOException cause) {
        super(cause.getMessage(), cause);
        this.places = places;
    }

    /** {@code failure} of reading {@code yaml}, naming the values when such a number is why. */
    static IOException named(String yaml, IOException failure) {
        Throwable cause = failure;
        while (cause != null && !(cause instanceof ArithmeticException)) cause = cause.getCause();
        if (cause == null) return failure;
        var places = new ArrayList<Place>();
        collect(JqYaml.parse(yaml), List.of(), yaml.lines().toList(), places);
        return places.isEmpty() ? failure : new HugeNumber(places, failure);
    }

    private static void collect(JqValue value, List<Object> at, List<String> lines, List<Place> places) {
        if (value instanceof JqObject object) {
            object.forEach((key, child) -> collect(child, SecretRedactor.with(at, key), lines, places));
        } else if (value instanceof JqArray array) {
            for (int i = 0; i < array.size(); i++) {
                collect(array.getElement(i), SecretRedactor.with(at, i), lines, places);
            }
        } else if (value instanceof JqNumber number && isHuge(number)) {
            places.add(new Place(SecretRedactor.label(at), line(number.sourceText(), lines)));
        }
    }

    private static boolean isHuge(JqNumber number) {
        try {
            number.toJavaObject();
            return false;
        } catch (ArithmeticException refused) {
            return true;
        }
    }

    private static int line(String written, List<String> lines) {
        int found = 0;
        for (int i = 0; written != null && i < lines.size(); i++) {
            if (!lines.get(i).contains(written)) continue;
            if (found > 0) return 0;
            found = i + 1;
        }
        return found;
    }

    /** The message for a person: which values, and what to do. */
    String friendly(String filename) {
        if (places.size() == 1) {
            var place = places.getFirst();
            return filename + (place.line > 0 ? ":" + place.line : "") + ": '" + place.path
                    + "' reads as a number too large for isx"
                    + " — if it is text, such as a token or a commit id, put it in quotes";
        }
        var named = places.stream().map(p -> "'" + p.path + "'" + (p.line > 0 ? " (line " + p.line + ")" : "")).toList();
        return filename + ": " + OutputFormat.andList(named) + " read as numbers too large for isx"
                + " — if they are text, such as a token or a commit id, put them in quotes";
    }
}
