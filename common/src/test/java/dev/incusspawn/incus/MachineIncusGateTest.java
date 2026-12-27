package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** No test reaches the machine's Incus unless it names {@link UnixSocketTransport#MACHINE_SOCKETS} (#3864). */
class MachineIncusGateTest {

    @Test
    void aTestJvmLooksForNoDaemon() {
        assertEquals(List.of(), UnixSocketTransport.SOCKET_CANDIDATES,
                "surefire must set ISX_TEST_ISOLATED (parent pom.xml)");
    }
}
