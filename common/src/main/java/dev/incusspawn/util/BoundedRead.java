package dev.incusspawn.util;

import java.io.IOException;
import java.io.InputStream;

/** Reads a whole answer into memory, refusing one longer than its reader allows. */
public final class BoundedRead {

    private BoundedRead() {}

    /** The answer arrived, but is longer than allowed: unlike a failed request, asking elsewhere hides it. */
    public static final class TooLargeException extends IOException {
        TooLargeException(String message) {
            super(message);
        }
    }

    /** All of {@code in}, which stays open; {@code what} names the answer in the error. */
    public static byte[] readAll(InputStream in, int maxBytes, String what) throws IOException {
        var bytes = in.readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new TooLargeException(what + " is longer than " + maxBytes + " bytes");
        }
        return bytes;
    }
}
