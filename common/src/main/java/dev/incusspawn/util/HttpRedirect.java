package dev.incusspawn.util;

/** The HTTP statuses that redirect a request to their {@code Location}. */
public final class HttpRedirect {

    private HttpRedirect() {}

    /**
     * Whether {@code status} redirects to a {@code Location} to follow: 301, 302, 303, 307 or 308.
     * Not every 3xx does: {@code 304 Not Modified} answers a conditional request and carries none.
     */
    public static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }
}
