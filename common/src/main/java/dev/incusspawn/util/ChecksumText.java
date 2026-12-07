package dev.incusspawn.util;

import java.nio.charset.StandardCharsets;

/**
 * The checksum a sidecar's body states, read one way by the proxy's cache and by {@code isx
 * doctor}'s check of a Maven mirror (#2681), so the two never disagree on what a usable
 * {@code .sha1} is.
 */
public final class ChecksumText {

    private ChecksumText() {}

    /**
     * The checksum {@code body} states, as lowercase hex of length {@code hexLength}, or null if
     * none is found. Repositories publish the bare hex, the {@code sha1sum} form
     * {@code "<hex>  <filename>"} (hex first) and the BSD/OpenSSL forms
     * {@code "SHA1(<filename>)= <hex>"} and {@code "MD5 (<filename>) = <hex>"} (hex last), all of
     * which Maven accepts.
     */
    public static String hex(byte[] body, int hexLength) {
        if (body == null || hexLength <= 0) return null;
        int start = 0;
        int end = body.length;
        while (start < end && (body[start] & 0xFF) <= ' ') start++;
        while (end > start && (body[end - 1] & 0xFF) <= ' ') end--;
        if (end - start < hexLength) return null;

        int firstEnd = start;
        while (firstEnd < end && !isAsciiWhitespace(body[firstEnd])) firstEnd++;
        var first = matchHex(body, start, firstEnd, hexLength);
        if (first != null) return first;
        if (firstEnd == end) return null;

        int lastStart = end;
        while (lastStart > start && !isAsciiWhitespace(body[lastStart - 1])) lastStart--;
        return matchHex(body, lastStart, end, hexLength);
    }

    private static String matchHex(byte[] body, int start, int end, int hexLength) {
        if (end - start != hexLength) return null;
        boolean hasUpper = false;
        for (int i = start; i < end; i++) {
            int b = body[i] & 0xFF;
            if ((b >= '0' && b <= '9') || (b >= 'a' && b <= 'f')) continue;
            if (b >= 'A' && b <= 'F') {
                hasUpper = true;
            } else {
                return null;
            }
        }
        if (!hasUpper) return new String(body, start, hexLength, StandardCharsets.US_ASCII);
        var lower = new byte[hexLength];
        for (int i = 0; i < hexLength; i++) {
            int b = body[start + i] & 0xFF;
            lower[i] = (byte) (b >= 'A' && b <= 'F' ? b + ('a' - 'A') : b);
        }
        return new String(lower, StandardCharsets.US_ASCII);
    }

    private static boolean isAsciiWhitespace(byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\r' || b == '\f' || b == 0x0B;
    }
}
