package dev.incusspawn.util;

/**
 * Gives the log records a host name, so that no thread has to look one up (#3030).
 * <p>
 * Both binaries log through jboss-logmanager, and every record it makes asks smallrye's
 * {@code HostName} for the machine's name: a JDK {@code System.Logger} call makes one at any
 * level, before the level is checked. The first such use initializes {@code HostName}, and in a
 * native image smallrye's substitution looks the name up in a buffer on the stack, which GraalVM
 * refuses on a virtual thread. So the first record made on a virtual thread fails the class's
 * initialization, and that record and every later one, on any thread, throw an error into the
 * code that logged. {@code isx mcp} handles each tool call on a virtual thread, so every call
 * failed (design/native-image.md "Log records never look up the host name").
 * <p>
 * With {@code jboss.qualified.host.name} set, {@code HostName} takes it and looks nothing up.
 * No output of either binary prints a record's host name, so the value only has to be a name.
 * Run it in each binary's entry point before any virtual thread is started; a value already set,
 * such as a JVM's {@code -D}, is kept.
 */
public final class LogHostName {

    /** The system property smallrye's {@code HostName} reads before it looks anything up. */
    static final String PROPERTY = "jboss.qualified.host.name";
    /** What the records carry: no output prints it. */
    static final String NAME = "isx";

    private LogHostName() {}

    /** Sets the host name log records carry unless one is set already; call before any virtual thread is started. */
    public static void set() {
        if (System.getProperty(PROPERTY) == null) {
            System.setProperty(PROPERTY, NAME);
        }
    }
}
