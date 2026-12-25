package dev.incusspawn.config;

import dev.incusspawn.util.BuildOutput;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What a command printed on one stream, in a guest or on the host, as isx captured it (#3163).
 * It may hold a credential, so wherever it is shown or joined to a message it is scrubbed:
 * {@link #toString} is {@link #scrubbed()}, so {@code "Failed: " + result.stderr()} is safe with nobody
 * remembering to make it so. Code that needs what was printed says so with {@link #forParsing},
 * which gives an ordinary {@code String} again, and so must not show it.
 */
public final class Printed {

    /** Shown when the one line there is has lost its start. */
    public static final String LINE_LEFT_OUT = "(a line too long to quote was left out)";

    private final String raw;
    /** What {@link #raw} is made of, one after the other: a single whole piece unless some of it was dropped. */
    private final List<Piece> pieces;

    /** What a piece's first line is. */
    private enum First {
        WHOLE,
        /** The end of a line whose start was dropped. */
        CUT,
        /** A whole line that is only there to say that more came before the ones to show. */
        EXTRA,
        /** isx's own, saying what was left out: no part of what was printed. */
        NOTE
    }

    /**
     * Text with nothing dropped inside it; {@code endCut} when its last line lost its end. Its {@code parts}
     * are one text to the scrub, which reads each one's escapes alone, as {@link SecretRedactor#scrubGuest} does.
     */
    private record Piece(List<String> parts, First first, boolean endCut) {

        Piece(String raw, First first, boolean endCut) {
            this(List.of(raw), first, endCut);
        }

        String raw() {
            return parts.size() == 1 ? parts.getFirst() : String.join("", parts);
        }

        /**
         * All of it through {@code scrub}, and only then without what a cut fell in: that may hold what
         * a credential on another line is known by, such as a private key's {@code BEGIN} header.
         * {@code drawn} when {@code scrub} gives what a terminal shows; {@code inKey} when the text before
         * a cut ended inside a private key, which then runs on to its {@code END} line, or through all of this.
         */
        String shown(Function<String[], String> scrub, boolean drawn, boolean inKey) {
            var text = scrub.apply(toScrub(inKey));
            if (raw().isBlank()) return text;
            // A key in the extra line with no END runs through the lines to show: they are redacted, not missing
            if (first == First.EXTRA && text.indexOf('\n') < 0) return SecretRedactor.marker("private-key");
            if (first != First.WHOLE) {
                // In a key, the cut line is a part of it, and so is redacted already
                if (!inKey && !(drawn && first == First.CUT && redrawnSince())) text = text.substring(lineEnd(text));
                text = SecretRedactor.withoutKeyEnd(text);
            }
            if (endCut) text = text.substring(0, text.lastIndexOf('\n') + 1);
            return first == First.CUT && text.isBlank() ? LINE_LEFT_OUT : text;
        }

        /** Its parts, after the header of the key they start in, if any, for the scrub to know it by. */
        private String[] toScrub(boolean inKey) {
            return (inKey ? Stream.concat(Stream.of(SecretRedactor.KEY_BEGIN_LINE), parts.stream()) : parts.stream())
                    .toArray(String[]::new);
        }

        /** Whether it ends inside a private key: the scrub then redacts whatever comes next. */
        boolean endsInKey(boolean inKey) {
            var next = Stream.concat(Stream.of(toScrub(inKey)), Stream.of("\n|")).toArray(String[]::new);
            return !SecretRedactor.scrubGuest(next).text().endsWith("|");
        }

        private static int lineEnd(String text) {
            int end = text.indexOf('\n');
            return end < 0 ? text.length() : end + 1;
        }

        /**
         * Whether the first line was redrawn, so that nothing of its cut start is shown: a line shows only
         * its last redraw. All of the text is compared, since a carriage return in a control string that
         * ends on a later line redraws nothing.
         */
        private boolean redrawnSince() {
            var start = parts.getFirst();
            int redraw = start.indexOf('\r');
            return redraw >= 0 && redraw < lineEnd(start)
                    && BuildOutput.guestText(start).equals(BuildOutput.guestText(start.substring(redraw + 1)));
        }
    }

    private Printed(List<Piece> pieces) {
        this.pieces = List.copyOf(pieces);
        this.raw = pieces.size() == 1 ? pieces.getFirst().raw() : pieces.stream().map(Piece::raw).collect(Collectors.joining());
    }

    /** {@code raw} as a command printed it; nothing for null. */
    public static Printed of(String raw) {
        return new Printed(List.of(new Piece(raw == null ? "" : raw, First.WHOLE, false)));
    }

    /**
     * The end of what a command printed, whose start was dropped wherever the cut fell. A credential
     * is not recognized by its end alone, so what is shown leaves out the first line (#3588), up to a
     * line feed or the carriage return a progress bar redraws itself with, and the rest of a private
     * key whose {@code BEGIN} header was dropped; {@link #forParsing} still has them.
     */
    public static Printed endOf(String raw) {
        return new Printed(List.of(new Piece(raw, First.CUT, false)));
    }

    /**
     * Both ends of what a command printed, whose middle was dropped, with {@code gap}, isx's own line
     * saying so, between them (#3594). What is shown leaves out the line, and the private key, that
     * the cut fell in on either side. A key the start ends inside, with no {@code END} line in the end
     * either, takes all of the end with it.
     */
    public static Printed endsOf(String start, String gap, String end) {
        return new Printed(List.of(new Piece(start, First.WHOLE, true), new Piece(gap, First.NOTE, false),
                new Piece(end, First.CUT, false)));
    }

    /**
     * This, of a command that was stopped or whose output was lost before its end (#3597). Its last line may
     * be part of a longer one, so what is shown leaves it out, unless it ends in blank space: then no word
     * was cut, and it may be the prompt the command waited at ({@code "Password: "}).
     */
    public Printed unfinished() {
        var last = pieces.getLast();
        var text = last.raw();
        if (last.first() == First.NOTE || text.isEmpty() || Character.isWhitespace(text.charAt(text.length() - 1))) return this;
        return withPiece(pieces.size() - 1, new Piece(last.parts(), last.first(), true));
    }

    /** {@code parts} one after the other, each still knowing where it was cut. */
    public static Printed join(Printed... parts) {
        var pieces = new ArrayList<Piece>();
        for (var part : parts) {
            for (var piece : part.pieces) {
                var before = pieces.isEmpty() ? null : pieces.getLast();
                // Nothing was dropped between them, so one scrub sees both
                if (before != null && !before.endCut() && piece.first() == First.WHOLE) {
                    pieces.set(pieces.size() - 1, new Piece(
                            Stream.concat(before.parts().stream(), piece.parts().stream()).toList(), before.first(), piece.endCut()));
                } else {
                    pieces.add(piece);
                }
            }
        }
        return pieces.isEmpty() ? of("") : new Printed(pieces);
    }

    /**
     * This, a log's last {@code lines} + 1 lines, as its last {@code lines}: that there is one more
     * says the log is longer, so a private key it starts inside is left out, as {@link #endOf} does.
     * The one more is scrubbed with the rest, since it may be that key's {@code BEGIN} header.
     */
    public Printed asLastLines(int lines) {
        long breaks = raw.chars().filter(c -> c == '\n').count() - (raw.endsWith("\n") ? 1 : 0);
        return breaks < lines ? this : withPiece(0, new Piece(pieces.getFirst().parts(), First.EXTRA, pieces.getFirst().endCut()));
    }

    /** This without its last line, one isx's own script added; all of it when that is its only one. */
    public Printed withoutLastLine() {
        var last = pieces.getLast();
        int end = last.raw().lastIndexOf('\n');
        return end < 0 ? this : withPiece(pieces.size() - 1, new Piece(last.raw().substring(0, end), last.first(), last.endCut()));
    }

    /** This without surrounding blank space, but for what follows a cut: that may end the line it fell in. */
    public Printed strip() {
        var last = pieces.getLast();
        var ended = withPiece(pieces.size() - 1, new Piece(last.raw().stripTrailing(), last.first(), last.endCut()));
        var first = ended.pieces.getFirst();
        return first.first() == First.WHOLE ? ended.withPiece(0, new Piece(first.raw().stripLeading(), first.first(), first.endCut())) : ended;
    }

    private Printed withPiece(int at, Piece piece) {
        var changed = new ArrayList<>(pieces);
        changed.set(at, piece);
        return new Printed(changed);
    }

    /**
     * Exactly what was printed, for code that reads a value from it, writes it back or hands it to
     * a program that asked for it: never for a message, an error or a log.
     */
    public String forParsing() {
        return raw;
    }

    /**
     * What code that joins this to other text hands to its own scrub: as printed when nothing was
     * dropped, so that the scrub sees all of it, else {@link #scrubbed()} already, since only this
     * knows what the cuts fell in.
     */
    public String toScrub() {
        return isCut() ? scrubbed().text() : raw;
    }

    /** Whether some of what was printed was dropped before isx had it, or is not to be shown. */
    private boolean isCut() {
        return pieces.size() > 1 || pieces.getFirst().first() != First.WHOLE || pieces.getFirst().endCut();
    }

    /**
     * All of it scrubbed, ready to show, without what a cut fell in; take a part, such as its last
     * line, from this.
     */
    public ScrubbedText scrubbed() {
        return new ScrubbedText(shown(parts -> SecretRedactor.scrubGuest(parts).text(), true));
    }

    /** {@link #scrubbed()} for code whose {@code scrub} of its own knows more secrets: it is handed all that was kept. */
    public String scrubbedBy(UnaryOperator<String> scrub) {
        return shown(parts -> scrub.apply(String.join("", parts)), false);
    }

    private String shown(Function<String[], String> scrub, boolean drawn) {
        var all = new StringBuilder();
        boolean inKey = false;
        for (int i = 0; i < pieces.size(); i++) {
            var piece = pieces.get(i);
            if (piece.first() == First.NOTE) {
                all.append(piece.raw());
                continue;
            }
            all.append(piece.shown(scrub, drawn, inKey));
            // A second scrub, so only for what comes after a cut
            if (i < pieces.size() - 1) inKey = piece.endsInKey(inKey);
        }
        return all.toString();
    }

    /** Whether nothing was printed; {@link #showsNothing} for whether a message has anything to quote. */
    public boolean isBlank() {
        return raw.isBlank();
    }

    /** Whether a message that quotes it would quote nothing: nothing was printed, or only a line that a cut fell in. */
    public boolean showsNothing() {
        return toString().isEmpty();
    }

    /** Whether it holds {@code text}, exactly as printed. */
    public boolean contains(String text) {
        return raw.contains(text);
    }

    /** {@link #scrubbed()}, without surrounding blank space, as a message quotes it. */
    @Override
    public String toString() {
        return scrubbed().strip().text();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Printed other && other.pieces.equals(pieces);
    }

    @Override
    public int hashCode() {
        return pieces.hashCode();
    }
}
