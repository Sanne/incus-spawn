package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventLogFoldTest {

    @Test
    void writeFullyLoopsAcrossShortChannelWrites() throws Exception {
        var payload = "folded event log line\n".repeat(10);
        var out = new ByteArrayOutputStream();
        var calls = new AtomicInteger();
        var channel = new WritableByteChannel() {
            private boolean open = true;

            @Override
            public int write(ByteBuffer src) {
                calls.incrementAndGet();
                int take = Math.min(7, src.remaining());
                var chunk = new byte[take];
                src.get(chunk);
                out.write(chunk, 0, take);
                return take;
            }

            @Override
            public boolean isOpen() { return open; }

            @Override
            public void close() { open = false; }
        };

        EventLogFold.writeFully(channel, ByteBuffer.wrap(payload.getBytes(StandardCharsets.UTF_8)));

        assertEquals(payload, out.toString(StandardCharsets.UTF_8));
        assertTrue(calls.get() > 1, "expected multiple short writes, got " + calls.get());
    }
}
