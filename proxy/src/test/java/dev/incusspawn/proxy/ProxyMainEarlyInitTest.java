package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProxyMainEarlyInitTest {

    private static final String POLLER_PROPERTY = "jdk.pollerMode";
    private static final String HOST_PROPERTY = "jboss.qualified.host.name";

    @Test
    void mainSetsPollerModeAndLogHostNameBeforeQuarkusRuns() {
        var prevPoller = System.getProperty(POLLER_PROPERTY);
        var prevHost = System.getProperty(HOST_PROPERTY);
        try {
            System.clearProperty(POLLER_PROPERTY);
            System.clearProperty(HOST_PROPERTY);

            ProxyMain.main(new String[]{"--version"});

            assertEquals("1", System.getProperty(POLLER_PROPERTY));
            assertEquals("isx", System.getProperty(HOST_PROPERTY));
        } finally {
            restore(POLLER_PROPERTY, prevPoller);
            restore(HOST_PROPERTY, prevHost);
        }
    }

    /** Text a program reads must not carry the digits of the user's locale (#3631). */
    @Test
    void mainFormatsIndependentlyOfTheUsersLocale() {
        var before = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("ar-EG"));
        try {
            ProxyMain.main(new String[]{"--version"});

            assertEquals("8454913", "%d".formatted(8454913));
        } finally {
            Locale.setDefault(before);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
