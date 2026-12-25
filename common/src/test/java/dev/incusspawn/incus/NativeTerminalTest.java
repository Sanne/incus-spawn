package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class NativeTerminalTest {

    @Test
    void makeRawBytesClearsLinuxProcessingFlagsAndSetsBlockingVmin() {
        var original = new byte[60];
        var seg = MemorySegment.ofArray(original);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, 0x0500); // ICRNL | IXON
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0x0005); // OPOST | ONLCR
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, 0x0130); // PARENB | CS8
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0x800B); // IEXTEN | ECHO | ICANON | ISIG
        original[17 + 6] = 0; // VMIN
        original[17 + 5] = 5; // VTIME

        var raw = NativeTerminal.makeRawBytes(original, false);
        var rawSeg = MemorySegment.ofArray(raw);

        assertEquals(0, rawSeg.get(ValueLayout.JAVA_INT_UNALIGNED, 0));
        assertEquals(0x0004, rawSeg.get(ValueLayout.JAVA_INT_UNALIGNED, 4), "OPOST cleared, other output bits kept");
        assertEquals(0x0030, rawSeg.get(ValueLayout.JAVA_INT_UNALIGNED, 8), "PARENB cleared, CS8 set");
        assertEquals(0, rawSeg.get(ValueLayout.JAVA_INT_UNALIGNED, 12), "ECHO|ICANON|ISIG|IEXTEN cleared");
        assertEquals(1, raw[17 + 6], "VMIN=1 for blocking reads");
        assertEquals(0, raw[17 + 5], "VTIME=0");
        assertNotEquals(raw[17 + 6], original[17 + 6], "original buffer is not mutated");
    }

    @Test
    void makeRawBytesClearsMacOsProcessingFlagsAndSetsBlockingVmin() {
        var original = new byte[72];
        var seg = MemorySegment.ofArray(original);
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 0, 0x0300L); // ICRNL | IXON
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 8, 0x0003L); // OPOST | ONLCR
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 16, 0x1300L); // PARENB | CS8
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 24, 0x0598L); // IEXTEN | ICANON | ISIG | ECHONL | ECHO
        original[32 + 16] = 0; // VMIN
        original[32 + 17] = 5; // VTIME

        var raw = NativeTerminal.makeRawBytes(original, true);
        var rawSeg = MemorySegment.ofArray(raw);

        assertEquals(0L, rawSeg.get(ValueLayout.JAVA_LONG_UNALIGNED, 0));
        assertEquals(0x0002L, rawSeg.get(ValueLayout.JAVA_LONG_UNALIGNED, 8));
        assertEquals(0x0300L, rawSeg.get(ValueLayout.JAVA_LONG_UNALIGNED, 16));
        assertEquals(0L, rawSeg.get(ValueLayout.JAVA_LONG_UNALIGNED, 24));
        assertEquals(1, raw[32 + 16], "VMIN=1 for blocking reads");
        assertEquals(0, raw[32 + 17], "VTIME=0");
    }

    @Test
    void nonTtyFdReturnsNullWithoutThrowing() {
        // Closed/invalid fd fails tcgetattr/ioctl cleanly and returns null/false
        assertNull(NativeTerminal.terminalSize(-1));
        assertNull(NativeTerminal.readTermios(-1));
        assertFalse(NativeTerminal.setRaw(-1, null));
        assertFalse(NativeTerminal.restoreTermios(-1, null));
    }

    @Test
    void inputTypedAheadSurvivesRawModeAndTheRestore() throws Throwable {
        try (var pty = new Pty(101, 37)) {
            assertArrayEquals(new int[]{101, 37}, NativeTerminal.terminalSize(pty.terminal));
            var saved = NativeTerminal.readTermios(pty.terminal);

            pty.type("partial");
            // Its echo shows the terminal has it, so a flush would discard it
            assertEquals("partial", pty.shown(7));
            assertTrue(NativeTerminal.setRaw(pty.terminal, saved));
            assertEquals("partial", pty.read(7), "typed before raw mode");

            pty.type("xafter\n");
            assertEquals("x", pty.read(1), "raw mode does not wait for the end of a line");
            assertTrue(NativeTerminal.restoreTermios(pty.terminal, saved));
            assertEquals("after\n", pty.read(6), "typed before the restore");
            assertArrayEquals(saved, NativeTerminal.readTermios(pty.terminal));
        }
    }

    /** A pseudo-terminal: {@code terminal} is the side isx runs on, {@code keyboard} the person's. */
    private static final class Pty implements AutoCloseable {
        private static final Linker LINKER = Linker.nativeLinker();
        private static final FunctionDescriptor TRANSFER = FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);
        private static final MethodHandle READ = function("read", TRANSFER);
        private static final MethodHandle WRITE = function("write", TRANSFER);
        private static final MethodHandle CLOSE = function("close",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        private static final MethodHandle OPENPTY = function("openpty",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));

        final int keyboard;
        final int terminal;

        Pty(int cols, int rows) throws Throwable {
            try (var arena = Arena.ofConfined()) {
                var fds = arena.allocate(ValueLayout.JAVA_INT, 2);
                var winsize = arena.allocateFrom(ValueLayout.JAVA_SHORT, (short) rows, (short) cols, (short) 0, (short) 0);
                assertEquals(0, (int) OPENPTY.invokeExact(fds, fds.asSlice(4), MemorySegment.NULL, MemorySegment.NULL, winsize));
                keyboard = fds.getAtIndex(ValueLayout.JAVA_INT, 0);
                terminal = fds.getAtIndex(ValueLayout.JAVA_INT, 1);
            }
        }

        void type(String keys) throws Throwable {
            try (var arena = Arena.ofConfined()) {
                long length = keys.length();
                assertEquals(length, (long) WRITE.invokeExact(keyboard, arena.allocateFrom(keys), length));
            }
        }

        String read(int length) throws Exception {
            return read(terminal, length);
        }

        String shown(int length) throws Exception {
            return read(keyboard, length);
        }

        /** Exactly {@code length} bytes; on a daemon thread, since a read of discarded input never returns. */
        private static String read(int fd, int length) throws Exception {
            return CompletableFuture.supplyAsync(() -> {
                try (var arena = Arena.ofConfined()) {
                    var buffer = arena.allocate(length);
                    long done = 0;
                    while (done < length) {
                        long n = (long) READ.invokeExact(fd, buffer.asSlice(done), length - done);
                        if (n <= 0) throw new IllegalStateException("read returned " + n + " after " + done + " bytes");
                        done += n;
                    }
                    return new String(buffer.toArray(ValueLayout.JAVA_BYTE), StandardCharsets.US_ASCII);
                } catch (Throwable t) {
                    throw new CompletionException(t);
                }
            }, task -> Thread.ofPlatform().daemon().start(task)).get(10, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            try {
                int ignored = (int) CLOSE.invokeExact(terminal);
                ignored = (int) CLOSE.invokeExact(keyboard);
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        private static MethodHandle function(String name, FunctionDescriptor descriptor) {
            return LINKER.downcallHandle(LINKER.defaultLookup().find(name).orElseThrow(), descriptor);
        }
    }
}
