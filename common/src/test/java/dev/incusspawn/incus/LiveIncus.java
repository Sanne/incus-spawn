package dev.incusspawn.incus;

import java.util.List;

/**
 * The real Incus the live tests of this package run against.
 *
 * <p>{@code -Disx.test.incus-socket=<path>} names its socket. A Mac needs it: surefire moves
 * {@code user.home}, under which isx looks for the VM's socket, so without the property the VM is
 * never found and an ordinary {@code mvn test} leaves it alone (#3873).
 *
 * <p>Without it these tests name the machine's sockets, since surefire hides those from every
 * other test (#3864).
 */
final class LiveIncus {

    static final String SOCKET_PROPERTY = "isx.test.incus-socket";

    private LiveIncus() {}

    /**
     * A connection to the named socket, or to this machine's own daemon when none is named; null
     * when that daemon is not there. A named socket that does not answer fails the test instead,
     * since a skip would look like the run the person asked for.
     */
    static IncusApi connect() {
        var socket = System.getProperty(SOCKET_PROPERTY);
        if (socket == null || socket.isBlank()) return IncusApi.tryConnect(UnixSocketTransport.MACHINE_SOCKETS);
        var api = IncusApi.tryConnect(List.of(socket));
        if (api == null) throw new IllegalStateException("No Incus answers at " + socket + " (-D" + SOCKET_PROPERTY + ")");
        return api;
    }
}
