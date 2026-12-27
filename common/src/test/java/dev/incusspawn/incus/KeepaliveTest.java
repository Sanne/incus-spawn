package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link IncusApi.Keepalive} stops without touching a ping in flight. Interrupting it would
 * close the socket, and with it whatever output was still unread in it. Waiting for it would
 * hang the exec behind a stdin write that the guest stopped reading.
 */
class KeepaliveTest {

    /** A socket whose ping blocks until released, recording whether the pinging thread was interrupted. */
    private static final class Socket implements IncusTransport.WsConnection {
        final CountDownLatch pinging = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CompletableFuture<Boolean> interruptedDuringPing = new CompletableFuture<>();
        final AtomicInteger pings = new AtomicInteger();
        volatile Thread pinger;
        @Override public byte[] readPayload() { return null; }
        @Override public byte[] readMessage() { return null; }
        @Override public long millisSinceLastReceived() { return 0; }
        @Override public boolean hasUnread() { return false; }
        @Override public void sendData(byte[] data, int offset, int length) {}
        @Override public void sendPing() {
            pinger = Thread.currentThread();
            pings.incrementAndGet();
            pinging.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            interruptedDuringPing.complete(Thread.currentThread().isInterrupted());
        }
        @Override public void sendClose() {}
        @Override public void close() {}
    }

    @Test
    @Timeout(10)
    void stoppingDuringAStuckPingReturnsAtOnceWithoutInterruptingIt() throws Exception {
        var socket = new Socket();
        var ended = new AtomicInteger();
        var keepalive = new IncusApi.Keepalive(socket, 1, Long.MAX_VALUE, () -> {}, ended::incrementAndGet);
        assertTrue(socket.pinging.await(5, TimeUnit.SECONDS));

        // The ping is stuck, as one queued behind a stdin write the guest stopped reading would be.
        CompletableFuture.runAsync(keepalive::stop).get(5, TimeUnit.SECONDS);
        socket.release.countDown();

        assertFalse(socket.interruptedDuringPing.get(5, TimeUnit.SECONDS), "the ping's write was interrupted");
        // Only the thread that pinged schedules the next ping, so once it ended with none due, none follows
        assertTrue(socket.pinger.join(Duration.ofSeconds(5)), "the pinging thread never ended");
        assertFalse(keepalive.pingDue(), "a ping is due after stop");
        assertEquals(1, socket.pings.get(), "no ping may follow stop");
        assertEquals(0, ended.get(), "a stopped keepalive did not end by itself");
    }

    /** An event stream nobody pings any more could block its reader forever, so it ends with its keepalive. */
    @Test
    @Timeout(10)
    void anEventStreamEndsWhenAPingFails() throws Exception {
        assertEventStreamEndsWhenPingThrows(new IOException("broken pipe"));
    }

    @Test
    @Timeout(10)
    void anEventStreamEndsWhenAPingFailsUnchecked() throws Exception {
        assertEventStreamEndsWhenPingThrows(new IllegalStateException("not an I/O failure"));
    }

    private static void assertEventStreamEndsWhenPingThrows(Exception failure) throws Exception {
        var closed = new CountDownLatch(1);
        var ws = mock(IncusTransport.WsConnection.class);
        doThrow(failure).when(ws).sendPing();
        doAnswer(call -> {
            closed.countDown();
            return null;
        }).when(ws).close();
        when(ws.readMessage()).thenAnswer(call -> {
            closed.await(); // a half-open link: nothing arrives until this side closes
            return null;
        });
        var transport = mock(IncusTransport.class);
        when(transport.openWebSocket(anyString())).thenReturn(ws);

        try (var events = new IncusApi(transport, 1).openEvents("lifecycle")) {
            assertNull(events.next());
        }
    }
}
