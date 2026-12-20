package dev.incusspawn.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * An identifier isx derives from a name it was given (a path, a URL, a tool or repo name), in one
 * {@link Kind} of target whose alphabet and length are declared here (#3196).
 * Two different inputs never get one identifier:
 * <ul>
 *   <li>The readable form escapes every character the target forbids, and the escape character
 *       itself, as {@code _} and two lower-case hex digits per UTF-8 byte, so {@code a.b} and
 *       {@code a-b} stay apart wherever the target allows only one of them.
 *   <li>An input whose readable form is not shorter than the kind's length takes the hashed
 *       form, exactly that long: the readable form cut, then {@code -} and a 128-bit hash of the
 *       whole input in lower-case base32. A readable form is always shorter, so it never
 *       equals a hashed one.
 * </ul>
 * The readable form keeps an input's case, so a kind serves only a target that tells case apart,
 * as Incus's names do; a case-insensitive file system, such as macOS's by default, is not one,
 * and a name stored there goes through {@link #caseApart} instead.
 * See design/derived-names.md "One encoding that cannot collide".
 */
public final class DerivedName {

    /** The bits of SHA-256 a hashed form keeps: a collision needs about 2^64 inputs. */
    static final int HASH_BITS = 128;

    private static final char ESCAPE = '_';
    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /** The length of {@link #hash}: 128 bits at 5 bits a character. */
    public static final int HASH_LENGTH = (HASH_BITS + 4) / 5;

    /**
     * A kind of target: what it is, its longest identifier, and the characters it takes besides
     * letters and digits. {@code _} is always the escape, so a kind's target must take it.
     */
    public record Kind(String what, int maxLength, String punctuation) {
        public Kind {
            if (punctuation.indexOf(ESCAPE) >= 0) {
                throw new IllegalArgumentException("'_' is the escape, not a character a " + what + " keeps");
            }
            if (punctuation.indexOf('-') < 0) {
                throw new IllegalArgumentException("A " + what + " must take '-', which ends the readable part of a hashed one");
            }
            if (maxLength < 1 + HASH_LENGTH) {
                throw new IllegalArgumentException("A " + what + " of " + maxLength + " characters has no room for the hash");
            }
        }

        /**
         * {@code input} as one identifier of this kind: readable when that is shorter than
         * {@link #maxLength}, else hashed, exactly {@code maxLength} long.
         *
         * @throws IllegalArgumentException when {@code input} is empty, which no target takes
         */
        public String of(String input) {
            if (input.isEmpty()) throw new IllegalArgumentException("A " + what + " needs a name to derive it from");
            var readable = readable(input);
            if (readable.length() < maxLength) return readable;
            return readable.substring(0, maxLength - 1 - HASH_LENGTH) + "-" + hash(input);
        }

        /** {@code input} with every character this kind does not take escaped. */
        String readable(String input) {
            var out = new StringBuilder(input.length());
            for (var b : input.getBytes(StandardCharsets.UTF_8)) {
                var c = (char) b;
                if (b >= 0 && (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                        || punctuation.indexOf(c) >= 0)) {
                    out.append(c);
                } else {
                    out.append(ESCAPE).append(HEX[(b >> 4) & 0xf]).append(HEX[b & 0xf]);
                }
            }
            return out.toString();
        }
    }

    /**
     * The name of a disk device hot-plugged into a running VM: at most 30 characters. Incus shares
     * a VM disk as the virtiofs tag {@code incus_<name>}, and a tag is at most 36 bytes, so it
     * hashes a longer one; on a hot-plug, though, incus-agent is still asked to mount the unhashed
     * tag and never finds it (#1513, Incus 6.23).
     */
    public static final Kind HOTPLUG_DEVICE = new Kind("hot-plugged device name", 30, ".-");

    private DerivedName() {}

    /** Marks an upper-case letter, itself, or a character outside printable ASCII, in {@link #caseApart}. */
    private static final char CASE_MARK = '^';

    /**
     * {@code name}, a file name or a relative path, in a form that a case-insensitive file system,
     * such as macOS's by default, still keeps apart from every other name's (#3225). Every
     * upper-case ASCII letter becomes {@code ^} and the letter in lower case, {@code ^} becomes
     * {@code ^^}, and every character outside printable ASCII becomes {@code ^{hex}} of its code
     * point. The result holds no upper-case letter and no character outside printable ASCII, so
     * neither case folding nor Unicode normalization can merge two results, and the escapes start
     * no other escape, so two names never get one result. A name in lower-case ASCII without
     * {@code ^} keeps its form, so files stored under such names before this encoding are still
     * found.
     */
    public static String caseApart(String name) {
        StringBuilder out = null;
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            String escape = null;
            if (cp >= 'A' && cp <= 'Z') {
                escape = new String(new char[] {CASE_MARK, (char) (cp - 'A' + 'a')});
            } else if (cp == CASE_MARK) {
                escape = "^^";
            } else if (cp < 0x20 || cp > 0x7e) {
                escape = "^{" + Integer.toHexString(cp) + "}";
            }
            if (escape != null && out == null) out = new StringBuilder(name.length() + 8).append(name, 0, i);
            if (out != null) {
                if (escape != null) out.append(escape);
                else out.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return out == null ? name : out.toString();
    }

    /** The first 128 bits of the SHA-256 of {@code input}'s UTF-8 bytes, in lower-case base32. */
    public static String hash(String input) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
        var out = new StringBuilder(HASH_LENGTH);
        for (int i = 0; i < HASH_LENGTH; i++) {
            int bit = i * 5, value = 0;
            for (int j = 0; j < 5; j++, bit++) {
                value <<= 1;
                if (bit < HASH_BITS) value |= (digest[bit / 8] >> (7 - bit % 8)) & 1;
            }
            out.append(BASE32[value]);
        }
        return out.toString();
    }
}
