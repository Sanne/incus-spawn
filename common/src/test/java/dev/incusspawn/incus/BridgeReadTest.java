package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BridgeReadTest {

    @Test
    void aSuccessfulReadServesEveryAsker() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet(BridgeAddress.BRIDGE, "ipv4.address")).thenReturn("10.166.11.1/24");
        var bridge = BridgeRead.of(incus);
        assertEquals("10.166.11.1", bridge.require().gateway());
        assertEquals("10.166.11.1", bridge.require().gateway());
        verify(incus, times(1)).networkConfigGet(BridgeAddress.BRIDGE, "ipv4.address");
    }

    @Test
    void aFailedReadIsReadAgainByTheNextAsker() {
        // A transient failure an early step absorbs must not fail a branch's configuration later
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet(BridgeAddress.BRIDGE, "ipv4.address"))
                .thenThrow(new IncusException("connection reset"))
                .thenReturn("10.166.11.1/24");
        var bridge = BridgeRead.of(incus);
        assertThrows(IncusException.class, bridge::address);
        assertEquals("10.166.11.1", bridge.require().gateway());
        assertEquals("10.166.11.1", bridge.require().gateway());
        verify(incus, times(2)).networkConfigGet(BridgeAddress.BRIDGE, "ipv4.address");
    }
}
