package dev.incusspawn.command;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.util.HostFile;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

/** Edits the one top-level VS Code setting isx owns, in place in the original JSON with comments. */
final class VscodeSettings {
    private static final String KEY = "remote.SSH.path";
    private static final String STRING = "\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\"";
    private static final Pattern STRING_OR_COMMENT = Pattern.compile(STRING + "|//[^\\r\\n]*+|/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern STRING_OR_TRAILING_COMMA = Pattern.compile(STRING + "|,(?=\\s*[}\\]])", Pattern.DOTALL);
    private static final Pattern TOKEN = Pattern.compile(STRING + "|[{}\\[\\],:]|[^\\s{}\\[\\],:]+", Pattern.DOTALL);

    private VscodeSettings() {}

    static void setSshPath(Path file, String path) throws IOException {
        var before = read(file);
        var original = before.isEmpty() ? "{}\n" : decode(file, before.get());
        var updated = withPath(file, original, path);
        if (!original.equals(updated)) {
            var writer = HostFile.at(file).durable().notFollowingLinks().ownerOnly();
            if (before.isEmpty()) {
                if (!writer.createOnce(updated)) throw changed(file);
            } else {
                if (!Arrays.equals(before.get(), read(file).orElse(null))) throw changed(file);
                writer.replace(updated);
            }
        }
        var actual = read(file).orElseThrow(() -> changed(file));
        var text = decode(file, actual);
        if (!withPath(file, text, path).equals(text)) throw changed(file);
    }

    private static Optional<byte[]> read(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("Cannot edit the symbolic link at " + file + ".");
        return HostFile.readIfPresent(file);
    }

    private static String decode(Path file, byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IOException("Cannot read " + file + " as UTF-8. Fix the file and run 'isx setup' again.", invalid);
        }
    }

    private static IOException changed(Path file) {
        return new IOException(file + " changed during setup. Run 'isx setup' again.");
    }

    /** Mask comments and trailing commas with spaces, keeping offsets into the original text. */
    private static String plainJson(String text) {
        var plain = new StringBuilder(text);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') plain.setCharAt(0, ' ');
        var comments = STRING_OR_COMMENT.matcher(text);
        while (comments.find()) {
            if (text.charAt(comments.start()) != '/') continue;
            for (int i = comments.start(); i < comments.end(); i++) plain.setCharAt(i, ' ');
        }
        var commas = STRING_OR_TRAILING_COMMA.matcher(plain);
        while (commas.find()) {
            if (plain.charAt(commas.start()) != ',') continue;
            int previous = commas.start() - 1;
            while (previous >= 0 && Character.isWhitespace(plain.charAt(previous))) previous--;
            if (previous >= 0 && "{[,".indexOf(plain.charAt(previous)) < 0) plain.setCharAt(commas.start(), ' ');
        }
        return plain.toString();
    }

    static String withPath(Path file, String text, String path) throws IOException {
        var plain = plainJson(text);
        var quoted = JqValues.serialize(JqString.of(path));
        try {
            if (!(Jjq.parseForeign(plain, file.toString()) instanceof JqObject root)) {
                throw new IllegalArgumentException("Expected a JSON object.");
            }
            var value = root.getField(KEY);
            if (value != null && value.isString() && value.asText().equals(path)) return text;

            var tokens = TOKEN.matcher(plain);
            tokens.find(); // the opening brace
            if (!root.keys().contains(KEY)) {
                var eol = text.contains("\r\n") ? "\r\n" : "\n";
                var setting = eol + "  \"" + KEY + "\": " + quoted + (root.size() == 0 ? eol : ",");
                return text.substring(0, tokens.end()) + setting + text.substring(tokens.end());
            }
            // The object has been validated: after each key and colon, one complete value follows.
            while (tokens.find()) {
                var key = Jjq.parseForeign(tokens.group(), file.toString()).asText();
                tokens.find(); // colon
                tokens.find(); // first token of the value
                int start = tokens.start();
                int depth = nesting(plain.charAt(start));
                while (depth > 0 && tokens.find()) depth += nesting(plain.charAt(tokens.start()));
                if (key.equals(KEY)) return text.substring(0, start) + quoted + text.substring(tokens.end());
                tokens.find(); // comma
            }
            throw new IllegalArgumentException("Could not locate the SSH setting.");
        } catch (RuntimeException invalid) {
            throw new IOException("Cannot edit " + file + ". Check its JSON settings and run 'isx setup' again.", invalid);
        }
    }

    private static int nesting(char first) {
        return switch (first) {
            case '{', '[' -> 1;
            case '}', ']' -> -1;
            default -> 0;
        };
    }
}
