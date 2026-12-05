package dev.incusspawn.proxy;

import io.vertx.core.http.HttpServerRequest;

/**
 * The coding a fake upstream answers in, as a server or CDN that compresses on the fly chooses it:
 * {@code br} unless the request's {@code Accept-Encoding} rules it out. A request without the header
 * accepts any coding (RFC 9110 §12.5.3), so it gets {@code br} too (#2963).
 */
final class NegotiatedCoding {

    private NegotiatedCoding() {}

    /** {@code br}, or null when the request accepts only other codings, {@code identity} among them. */
    static String chosen(HttpServerRequest req) {
        var accepted = req.getHeader("Accept-Encoding");
        if (accepted == null) return "br";
        for (var item : accepted.split(",")) {
            var parts = item.split(";");
            var coding = parts[0].strip();
            var weight = parts.length > 1 ? parts[1].strip() : "q=1";
            var refused = weight.startsWith("q=") && Double.parseDouble(weight.substring(2)) == 0;
            if (!refused && (coding.equalsIgnoreCase("br") || coding.equals("*"))) return "br";
        }
        return null;
    }
}
